import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { toHistoryPage, toHistorySnapshot } from '../../api/history';
import { entries, page, TXS } from '../../test/replayRun';
import { foldContextOf } from './fold';
import { POLL_MS, ReplayLoader, WAKE_DEBOUNCE_MS } from './loader';
import { lastTx } from './timeline';

const ctx = foldContextOf([{ key: 'resize', from: 'list' }]);

function makeLoader(answer: (afterSeq: number) => unknown, opts: { maxLoaded?: number; initial?: number | null; snapshot?: (tx: number) => unknown } = {}) {
  const calls: number[] = [];
  const snapshots: number[] = [];
  const loader = new ReplayLoader({
    ctx,
    maxLoaded: opts.maxLoaded,
    initial: opts.initial ?? null,
    fetchPage: (afterSeq) => {
      calls.push(afterSeq);
      return Promise.resolve(toHistoryPage(answer(afterSeq)));
    },
    fetchSnapshot: (tx) => {
      snapshots.push(tx);
      return Promise.resolve(toHistorySnapshot(opts.snapshot?.(tx) ?? {}));
    },
  });
  return { loader, calls, snapshots };
}

const flush = async () => {
  for (let i = 0; i < 10; i++) await Promise.resolve();
};

beforeEach(() => {
  vi.useFakeTimers();
});
afterEach(() => {
  vi.useRealTimers();
});

describe('history loader', () => {
  it('pages from the cursor until hasMore is false, then stops polling a complete history', async () => {
    const { loader, calls } = makeLoader((afterSeq) => page({ afterSeq, limit: 6 }));
    loader.start();
    await flush();
    const s = loader.getState();
    expect(s.view).toBe('replay');
    expect(calls).toEqual([0, 6, 12, 18]);
    expect(lastTx(s.timeline)).toBe(TXS.length);
    expect(s.lastPosition).toBe(15);
    await vi.advanceTimersByTimeAsync(POLL_MS * 3);
    expect(calls).toHaveLength(4);
    loader.dispose();
  });

  it('holds back a transaction a page cut in half, and only uses nextAfterSeq as the cursor', async () => {
    // Entry 3 is the first half of tx 3; the page ends there.
    const { loader, calls } = makeLoader((afterSeq) => (afterSeq === 0 ? { ...page({ afterSeq, limit: 3, complete: false }), hasMore: false } : page({ afterSeq, complete: false })));
    loader.start();
    await flush();
    expect(lastTx(loader.getState().timeline)).toBe(2);
    expect(loader.getState().timeline.pending).toHaveLength(1);
    await vi.advanceTimersByTimeAsync(POLL_MS);
    await flush();
    expect(calls).toEqual([0, 3]);
    expect(lastTx(loader.getState().timeline)).toBe(15);
    loader.dispose();
  });

  it('reads again on a wake-up (debounced) and at least every 2 s while not complete', async () => {
    const live = entries(TXS.slice(0, 5));
    let all = live;
    const { loader, calls } = makeLoader((afterSeq) => page({ afterSeq, all, complete: false }));
    loader.start();
    await flush();
    expect(calls).toEqual([0]);
    // Three wake-ups in a burst make one read.
    loader.wake();
    loader.wake();
    loader.wake();
    all = entries(TXS.slice(0, 7));
    await vi.advanceTimersByTimeAsync(WAKE_DEBOUNCE_MS);
    await flush();
    expect(calls).toEqual([0, live.length]);
    expect(lastTx(loader.getState().timeline)).toBe(7);
    await vi.advanceTimersByTimeAsync(POLL_MS);
    await flush();
    expect(calls.length).toBe(3);
    loader.dispose();
  });

  it('stops at complete and starts again after a wake-up (a requeue)', async () => {
    let complete = true;
    let all = entries(TXS.slice(0, 5));
    const { loader, calls } = makeLoader((afterSeq) => page({ afterSeq, all, complete }));
    loader.start();
    await flush();
    await vi.advanceTimersByTimeAsync(POLL_MS * 2);
    expect(calls).toEqual([0]);
    complete = false;
    all = entries(TXS.slice(0, 6));
    loader.wake();
    await vi.advanceTimersByTimeAsync(WAKE_DEBOUNCE_MS);
    await flush();
    expect(lastTx(loader.getState().timeline)).toBe(6);
    expect(loader.getState().meta?.complete).toBe(false);
    await vi.advanceTimersByTimeAsync(POLL_MS);
    await flush();
    expect(calls.length).toBe(3);
    loader.dispose();
  });

  it('a gap ends the replay and lists the suffix from firstSeq', async () => {
    const all = entries();
    const { loader, calls } = makeLoader((afterSeq) =>
      afterSeq === 0 ? { ...page({ afterSeq, all, limit: 3, complete: false }), hasMore: false } : page({ afterSeq, all, firstSeq: 13, complete: false }),
    );
    loader.start();
    await flush();
    expect(loader.getState().view).toBe('replay');
    await vi.advanceTimersByTimeAsync(POLL_MS);
    await flush();
    const s = loader.getState();
    expect(calls).toEqual([0, 3]);
    expect(s.view).toBe('list');
    expect(s.gap).toBe(true);
    expect(s.list[0]?.seq).toBe(13);
    loader.dispose();
  });

  it('a pruned prefix is listed, not replayed; a run without history says so', async () => {
    const all = entries().filter((e) => (e as { seq: number }).seq >= 10);
    const pruned = makeLoader((afterSeq) => page({ afterSeq, all, firstSeq: 10 }));
    pruned.loader.start();
    await flush();
    expect(pruned.loader.getState().view).toBe('list');
    expect(pruned.loader.getState().gap).toBe(false);
    expect(pruned.loader.getState().list.map((e) => e.seq)).toEqual([10, 11, 12, 13, 14, 15, 16, 17, 18, 19]);

    const none = makeLoader((afterSeq) => page({ afterSeq, all: [], recorded: false, complete: false }));
    none.loader.start();
    await flush();
    expect(none.loader.getState().view).toBe('unrecorded');
    await vi.advanceTimersByTimeAsync(POLL_MS * 2);
    expect(none.calls).toEqual([0]);
    pruned.loader.dispose();
    none.loader.dispose();
  });

  it('a history too long to hold opens by snapshot and folds forward from there', async () => {
    const all = entries();
    const { loader, calls, snapshots } = makeLoader((afterSeq) => page({ afterSeq, all, limit: 4 }), {
      maxLoaded: 6,
      initial: 9,
      snapshot: (tx) => ({
        runId: 'r',
        tx,
        seq: 9,
        ts: '2026-12-09T10:15:32.040Z',
        runState: 'RUNNING',
        tasks: [{ id: 'b1', key: 'resize[1]', state: 'READY', attempt: 1, createdTx: 3, lastChangeTx: 8 }],
        edges: [],
        fanOuts: [{ key: 'resize', expanded: true, count: 3 }],
      }),
    });
    loader.start();
    await flush();
    await vi.advanceTimersByTimeAsync(0);
    await flush();
    const s = loader.getState();
    expect(snapshots).toEqual([8]);
    expect(s.windowed).toBe(true);
    expect(s.timeline.base.tx).toBe(8);
    expect(calls).toContain(9);
    expect(s.lastPosition).toBe(15);
    expect(s.folder.at(s.timeline, 9).tasks.get('resize[2]')?.state).toBe('SUCCEEDED');
    expect(s.folder.at(s.timeline, 9).tasks.get('resize[1]')?.state).toBe('READY');
    loader.dispose();
  });
});
