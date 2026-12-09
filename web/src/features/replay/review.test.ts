import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ApiError } from '../../api/client';
import { toHistoryEntry, toHistoryPage, toHistorySnapshot, type HistoryEntry, type HistorySnapshot } from '../../api/history';
import { toRunDetail } from '../../api/normalize';
import { entries, longTxs, page, runBody } from '../../test/replayRun';
import { applyTransaction, emptyFold, foldContextOf, foldFromSnapshot, graphAt } from './fold';
import { POLL_MS, ReplayLoader, WAKE_DEBOUNCE_MS } from './loader';
import { createFolder, emptyTimeline, ingest, lastTx, nextChangeIn, prevChangeOf, timelineFrom } from './timeline';

/**
 * Regression tests for the independent review of the replay client: each fails without its fix.
 */

const ctx = foldContextOf([{ key: 'resize', from: 'list' }]);
const parse = (raw: Record<string, unknown>[]): HistoryEntry[] => raw.map((e) => toHistoryEntry(e)).filter((e): e is HistoryEntry => e !== null);

function deferred<T>() {
  let resolve: (v: T) => void = () => undefined;
  let reject: (e: unknown) => void = () => undefined;
  const promise = new Promise<T>((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
}

interface Call {
  afterSeq: number;
  limit: number | undefined;
}

function loaderWith(
  answer: (afterSeq: number, limit: number | undefined) => unknown,
  opts: { maxLoaded?: number; initial?: number | null; snapshot?: (tx: number) => Promise<unknown> } = {},
) {
  const calls: Call[] = [];
  const snapshots: number[] = [];
  const loader = new ReplayLoader({
    ctx,
    maxLoaded: opts.maxLoaded,
    initial: opts.initial ?? null,
    fetchPage: async (afterSeq, _signal, limit) => {
      calls.push({ afterSeq, limit });
      const raw = await Promise.resolve(answer(afterSeq, limit));
      return toHistoryPage(raw);
    },
    fetchSnapshot: async (tx) => {
      snapshots.push(tx);
      return toHistorySnapshot(await (opts.snapshot?.(tx) ?? Promise.resolve({})));
    },
  });
  return { loader, calls, snapshots };
}

const flush = async () => {
  for (let i = 0; i < 20; i++) await Promise.resolve();
};

/** A snapshot of the long history at `tx`: one task, `list`, last changed at `tx`. */
const longSnapshot = (tx: number, seq = tx): HistorySnapshot => ({
  runId: 'r',
  tx,
  seq,
  ts: '2026-12-09T10:15:31.000Z',
  runState: 'RUNNING',
  workflow: { id: 'w1', name: 'thumbnails', version: 1 },
  tasks: [
    { id: 'a1', key: 'list', state: tx % 2 === 0 ? 'RUNNING' : 'READY', attempt: Math.ceil((tx - 1) / 2), workerId: null, error: null, fanOut: null, copiedFromTaskId: null, createdTx: 1, lastChangeTx: tx },
  ],
  edges: [],
  fanOuts: [],
});

beforeEach(() => {
  vi.useFakeTimers();
});
afterEach(() => {
  vi.useRealTimers();
});

describe('review: the window stays bounded', () => {
  it('paused at the first position, polling a growing history never holds more than the limit', async () => {
    let all = entries(longTxs(40));
    const { loader, calls } = loaderWith((afterSeq, limit) => page({ afterSeq, all, limit: limit ?? 10, complete: false }), { maxLoaded: 20, initial: 1 });
    loader.start();
    await flush();
    loader.ensure(1);
    for (let i = 0; i < 6; i++) {
      all = entries(longTxs(40 + 10 * (i + 1)));
      await vi.advanceTimersByTimeAsync(POLL_MS);
      await flush();
    }
    const s = loader.getState();
    expect(s.timeline.entryCount).toBeLessThanOrEqual(20);
    expect(s.timeline.base.tx).toBe(0);
    // Further reads only probe the figures: the slider still learns how far the history goes.
    expect(calls.some((c) => c.limit === 1)).toBe(true);
    expect(s.lastPosition).toBe(100);
    loader.dispose();
  });
});

describe('review: a failed page of the first load', () => {
  it('surfaces the error and retries from the last cursor after Retry-After', async () => {
    let fail = true;
    const { loader, calls } = loaderWith((afterSeq) => {
      if (afterSeq === 6 && fail) {
        fail = false;
        throw new ApiError(503, { title: 'busy', status: 503 }, 'application/problem+json', 1);
      }
      return page({ afterSeq, limit: 6 });
    });
    loader.start();
    await flush();
    expect(loader.getState().error).toBeInstanceOf(ApiError);
    expect(loader.getState().view).toBe('loading');
    await vi.advanceTimersByTimeAsync(1000);
    await flush();
    expect(calls.map((c) => c.afterSeq)).toEqual([0, 6, 6, 12, 18]);
    expect(loader.getState().error).toBeNull();
    expect(loader.getState().view).toBe('replay');
    loader.dispose();
  });
});

describe('review: seeks and snapshots', () => {
  it('a seek back to a held position abandons a snapshot still on its way', async () => {
    const all = entries(longTxs(30));
    const pending = deferred<unknown>();
    const { loader } = loaderWith((afterSeq) => page({ afterSeq, all, limit: 10 }), { maxLoaded: 12, initial: 1, snapshot: () => pending.promise });
    loader.start();
    await flush();
    // Opened at 1 by snapshot? No: position 1 starts from the empty fold and pages forward.
    await vi.advanceTimersByTimeAsync(0);
    await flush();
    const before = loader.getState().timeline;
    expect(before.base.tx).toBe(0);
    loader.ensure(25);
    await vi.advanceTimersByTimeAsync(200);
    await flush();
    loader.ensure(2);
    pending.resolve(longSnapshot(24));
    await flush();
    await vi.advanceTimersByTimeAsync(0);
    await flush();
    const after = loader.getState();
    expect(after.timeline.base.tx).toBe(0);
    expect(after.jumping).toBe(false);
    loader.dispose();
  });

  it('a snapshot refused with 409 lists the stored entries from the start, and drops rows retention removes later', async () => {
    const all = entries(longTxs(30));
    let firstSeq = 1;
    const { loader, calls } = loaderWith((afterSeq) => page({ afterSeq, all, firstSeq, limit: 10 }), {
      maxLoaded: 12,
      initial: 1,
      snapshot: () => Promise.reject(new ApiError(409, { title: 'not replayable', status: 409 }, 'application/problem+json')),
    });
    loader.start();
    await flush();
    firstSeq = 5;
    const before = calls.length;
    loader.ensure(25);
    await vi.advanceTimersByTimeAsync(200);
    await flush();
    const s = loader.getState();
    expect(s.view).toBe('list');
    // The list is read from the start of what is stored, not from the old replay cursor.
    expect(calls[before]?.afterSeq).toBe(0);
    expect(s.list.map((e) => e.seq)).toEqual(Array.from({ length: 12 }, (_, i) => 19 + i));
    expect(s.timeline.entryCount).toBe(0);
    // Retention moves on: rows below the new first entry leave the list.
    firstSeq = 25;
    await vi.advanceTimersByTimeAsync(POLL_MS);
    await flush();
    expect(loader.getState().list.map((e) => e.seq)).toEqual([25, 26, 27, 28, 29, 30]);
    loader.dispose();
  });

  it('a wake-up during a jump\'s first page is not lost when that page says complete', async () => {
    const all = entries(longTxs(30));
    let grown = false;
    const firstPage = deferred<unknown>();
    let jumped = false;
    const { loader, calls } = loaderWith(
      (afterSeq) => {
        if (jumped && afterSeq === 24) return firstPage.promise;
        return page({ afterSeq, all: grown ? entries(longTxs(31)) : all, limit: 10, complete: !grown });
      },
      { maxLoaded: 12, initial: 1, snapshot: (tx) => Promise.resolve(longSnapshot(tx)) },
    );
    loader.start();
    await flush();
    jumped = true;
    loader.ensure(25);
    await vi.advanceTimersByTimeAsync(200);
    await flush();
    // The page after the snapshot is on its way; a requeue commits and wakes the loader.
    loader.wake();
    await vi.advanceTimersByTimeAsync(WAKE_DEBOUNCE_MS);
    grown = true;
    firstPage.resolve(page({ afterSeq: 24, all, limit: 10, complete: true }));
    await flush();
    await vi.advanceTimersByTimeAsync(0);
    await flush();
    expect(calls.filter((c) => c.afterSeq >= 24).length).toBeGreaterThanOrEqual(2);
    expect(lastTx(loader.getState().timeline)).toBe(31);
    loader.dispose();
  });

  it('a page that does not continue the cursor is refused, not silently dropped', async () => {
    const all = entries();
    const { loader } = loaderWith((afterSeq) => (afterSeq === 0 ? { ...page({ afterSeq, all, limit: 3, complete: false }), hasMore: false } : { ...page({ afterSeq: afterSeq + 2, all }), gap: false }));
    loader.start();
    await flush();
    await vi.advanceTimersByTimeAsync(POLL_MS);
    await flush();
    expect(loader.getState().error).toBeInstanceOf(Error);
    expect(lastTx(loader.getState().timeline)).toBe(2);
    loader.dispose();
  });
});

describe('review: checkpoints and folds', () => {
  it('keeps checkpoints within a slot budget and shares unchanged task records', () => {
    const list = parse(entries(longTxs(1001)));
    const timeline = ingest(emptyTimeline(), list, list.length);
    const folder = createFolder(timeline.base, ctx, 9);
    folder.at(timeline, 1000);
    expect(folder.checkpoints()).toBeLessThanOrEqual(3);
    const a = folder.at(timeline, 500);
    const b = folder.at(timeline, 501);
    expect(a.tasks.get('collect')).toBe(b.tasks.get('collect'));
  });

  it('a position looks the same folded here or reached by a snapshot (no backoff carried)', () => {
    const list = parse(entries());
    const fold = emptyFold();
    for (let tx = 1; tx <= 8; tx++) applyTransaction(fold, list.filter((e) => e.tx === tx), ctx);
    const snap = foldFromSnapshot(
      toHistorySnapshot({
        tx: 8,
        seq: 9,
        runState: 'RUNNING',
        tasks: [...fold.tasks.values()].map((t) => ({ ...t, id: t.taskId })),
        fanOuts: [{ key: 'resize', expanded: true, count: 3 }],
      }),
    );
    const run = toRunDetail(runBody());
    const local = graphAt(fold, run).tasks.find((t) => t.key === 'resize[1]');
    const jumped = graphAt(snap, run).tasks.find((t) => t.key === 'resize[1]');
    expect(local?.availableAt).toBeNull();
    expect(local).toEqual(jumped);
  });
});

describe('review: stepping between a task\'s changes beyond the window', () => {
  it('finds the previous change from the base fold of a snapshot window', () => {
    const base = foldFromSnapshot(toHistorySnapshot(longSnapshot(20)));
    const rest = parse(entries(longTxs(30))).filter((e) => e.tx > 20);
    const timeline = ingest(timelineFrom(base), rest, rest[rest.length - 1]?.seq ?? 0);
    const folder = createFolder(base, ctx);
    expect(prevChangeOf(folder, timeline, 'list', 21)).toBe(20);
    expect(prevChangeOf(folder, timeline, 'list', 23)).toBe(22);
    expect(nextChangeIn(timeline, 'list', 'a1', 21)).toBe(22);
  });

  it('reads on until the next change of a task shows up', async () => {
    const all = entries(longTxs(60));
    const { loader } = loaderWith((afterSeq) => page({ afterSeq, all, limit: 10 }), { maxLoaded: 30, initial: 1 });
    loader.start();
    await flush();
    loader.ensure(1);
    const held = lastTx(loader.getState().timeline);
    expect(held).toBeLessThan(60);
    const found = loader.findForward((t) => (lastTx(t) >= held + 5 ? held + 5 : null));
    await flush();
    await vi.advanceTimersByTimeAsync(0);
    await flush();
    await expect(found).resolves.toBe(held + 5);
    loader.dispose();
  });
});
