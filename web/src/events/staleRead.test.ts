import { QueryClient, QueryObserver, type QueryKey } from '@tanstack/react-query';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { toRunDetail, toRunSummary } from '../api/normalize';
import { fetchAllLogs, fetchRun, keys } from '../api/queries';
import { retryRead } from '../api/retry';
import { READ_TIMEOUT_MS, RUN_READ_TIMEOUT_MS, withTimeLimit } from '../api/timeLimit';
import { triggerKeys } from '../api/triggerQueries';
import type { LogLine, Page, RunDetail, RunSummary } from '../api/types';
import { createDispatcher, FAILED_RUN_RETRY_MS, LIST_CATCH_UP_MS } from './dispatch';
import type { TaskStateChanged, TriggerFired } from './eventTypes';

/**
 * Events that arrive while a REST read is on its way. Every read here is answered by hand, so each
 * interleaving of "read sent, event delivered, answer received" is fixed.
 */

const at = (second: number) => `2026-12-14T02:08:${String(second).padStart(2, '0')}.000Z`;

const task = (key: string, state: string, attempt: number, second: number) => ({
  id: `id-${key}`, key, handler: 'echo', state, attempt, maxAttempts: 3, updatedAt: at(second),
});

const runBody = (tasks: unknown[], state = 'RUNNING') => ({
  id: 'r', workflow: { id: 'w', name: 'wf', version: 1 }, state, createdAt: at(0), tasks, edges: [],
});

const changed = (key: string, previousState: TaskStateChanged['previousState'], state: TaskStateChanged['state'], attempt: number, second: number): TaskStateChanged => ({
  type: 'task.state_changed', runId: 'r', taskId: `id-${key}`, taskKey: key, state, previousState, attempt,
  workerId: 'w1', leaseUntil: null, availableAt: null, error: null, ts: at(second),
});

let client: QueryClient;
let dispatcher: ReturnType<typeof createDispatcher>;
let reads: { path: string; answer: (body: unknown) => void; fail: () => void }[];
let unsubscribes: (() => void)[];

/** Mounts a query the way a page does. */
function watch(queryKey: QueryKey, queryFn: (context: { signal: AbortSignal }) => Promise<unknown>) {
  unsubscribes.push(new QueryObserver(client, { queryKey, queryFn, staleTime: 30_000 }).subscribe(() => undefined));
}
const watchRun = () => {
  watch(keys.run('r'), ({ signal }) => fetchRun(client, 'r', signal));
};

const states = () => client.getQueryData<RunDetail>(keys.run('r'))?.tasks.map((t) => `${t.key} ${t.state}`);
const settle = () => vi.advanceTimersByTimeAsync(0);

beforeEach(() => {
  vi.useFakeTimers();
  reads = [];
  unsubscribes = [];
  vi.stubGlobal('fetch', vi.fn((input: string, init?: RequestInit) =>
    new Promise<Response>((resolve, reject) => {
      init?.signal?.addEventListener('abort', () => {
        reject(new DOMException('aborted', 'AbortError'));
      });
      reads.push({
        path: input,
        answer: (body) => {
          resolve(new Response(JSON.stringify(body), { status: 200, headers: { 'Content-Type': 'application/json' } }));
        },
        fail: () => {
          resolve(new Response('{}', { status: 500 }));
        },
      });
    }),
  ));
  client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  dispatcher = createDispatcher(client);
});

afterEach(() => {
  dispatcher.dispose();
  for (const stop of unsubscribes) stop();
  client.clear();
  vi.unstubAllGlobals();
  vi.useRealTimers();
});

describe('a run read while events arrive', () => {
  it('never shows a task started next to a parent whose end fell between the two streams', async () => {
    // The answer of "start a run" already shows warm-up running.
    client.setQueryData(keys.run('r'), toRunDetail(runBody([task('warm-up', 'RUNNING', 1, 1), task('long-sleep', 'PENDING', 0, 0)])));
    watchRun();
    // warm-up succeeds while the page moves from the workflow's stream to the run's: no stream brings that event.
    dispatcher.resync('r');
    dispatcher.dispatch(changed('long-sleep', 'READY', 'RUNNING', 1, 3));
    await settle();
    expect(states()).toEqual(['warm-up RUNNING', 'long-sleep PENDING']);

    // The read was taken before long-sleep started; its event is applied on top.
    reads.at(-1)?.answer(runBody([task('warm-up', 'SUCCEEDED', 1, 2), task('long-sleep', 'READY', 0, 2)]));
    await settle();
    expect(states()).toEqual(['warm-up SUCCEEDED', 'long-sleep RUNNING']);
  });

  it('reads the run again when the first read was sent before the stream opened', async () => {
    watchRun();
    const early = reads.at(-1);
    // warm-up ends and long-sleep becomes ready after that read and before the stream opens.
    dispatcher.resync('r');
    dispatcher.dispatch(changed('long-sleep', 'READY', 'RUNNING', 1, 3));
    await settle();
    early?.answer(runBody([task('warm-up', 'RUNNING', 1, 1), task('long-sleep', 'PENDING', 0, 0)]));
    await settle();
    expect(reads).toHaveLength(2);
    reads[1]?.answer(runBody([task('warm-up', 'SUCCEEDED', 1, 2), task('long-sleep', 'READY', 0, 2)]));
    await settle();
    expect(states()).toEqual(['warm-up SUCCEEDED', 'long-sleep RUNNING']);
  });

  it('keeps the end of a run that an older answer does not know yet', async () => {
    client.setQueryData(keys.run('r'), toRunDetail(runBody([task('warm-up', 'RUNNING', 1, 1)])));
    watchRun();
    dispatcher.resync('r');
    dispatcher.dispatch(changed('warm-up', 'RUNNING', 'SUCCEEDED', 1, 2));
    dispatcher.dispatch({ type: 'run.state_changed', runId: 'r', state: 'SUCCEEDED', previousState: 'RUNNING', ts: at(2) });
    reads.at(-1)?.answer(runBody([task('warm-up', 'RUNNING', 1, 1)]));
    await settle();
    expect(states()).toEqual(['warm-up SUCCEEDED']);
    expect(client.getQueryData<RunDetail>(keys.run('r'))?.state).toBe('SUCCEEDED');
  });

  it('applies the waiting events when the read fails', async () => {
    client.setQueryData(keys.run('r'), toRunDetail(runBody([task('warm-up', 'RUNNING', 1, 1)])));
    watchRun();
    dispatcher.resync('r');
    dispatcher.dispatch(changed('warm-up', 'RUNNING', 'SUCCEEDED', 1, 2));
    reads.at(-1)?.fail();
    await settle();
    expect(states()).toEqual(['warm-up SUCCEEDED']);
  });
});

describe('a run read that is abandoned', () => {
  it('does not keep later events waiting', async () => {
    client.setQueryData(keys.run('r'), toRunDetail(runBody([task('warm-up', 'RUNNING', 1, 1)])));
    watchRun();
    void client.refetchQueries({ queryKey: keys.run('r') });
    dispatcher.dispatch(changed('warm-up', 'RUNNING', 'SUCCEEDED', 1, 2));
    expect(states()).toEqual(['warm-up RUNNING']);
    // The page goes away: its read is aborted and nothing reads the run again while it is fresh.
    unsubscribes.pop()?.();
    await settle();
    expect(states()).toEqual(['warm-up SUCCEEDED']);
  });
});

describe('other reads while events arrive', () => {
  it('reads the runs list again when a run changed during the read', async () => {
    const summary = (state: string, taskCounts: Record<string, number>) => toRunSummary({ id: 'r', workflowName: 'wf', workflowVersion: 1, state, createdAt: at(0), finishedAt: null, taskCounts });
    const key = keys.runs(null, 0);
    const listed = () => client.getQueryData<Page<RunSummary>>(key)?.items[0];
    watch(key, async ({ signal }) => (await fetch('/runs', { signal })).json());
    dispatcher.dispatch({ type: 'run.state_changed', runId: 'r', state: 'SUCCEEDED', previousState: 'RUNNING', ts: at(2) });
    // Not restarted while it runs: a busy stream must not keep a slow list from ever arriving.
    await vi.advanceTimersByTimeAsync(2000);
    expect(reads).toHaveLength(1);
    reads[0]?.answer({ items: [summary('RUNNING', { RUNNING: 1 })], page: 0, size: 50, total: 1 });
    await settle();
    expect(listed()?.state).toBe('RUNNING');
    await vi.advanceTimersByTimeAsync(LIST_CATCH_UP_MS);
    reads[1]?.answer({ items: [summary('SUCCEEDED', { SUCCEEDED: 1 })], page: 0, size: 50, total: 1 });
    await settle();
    expect(listed()?.state).toBe('SUCCEEDED');
  });

  it('keeps a log line that arrives during the first read of the log', async () => {
    const line = (id: number) => ({ id, attempt: 1, ts: at(id), level: 'INFO', message: `line ${String(id)}` });
    watch(keys.taskLogs('t'), ({ signal }) => fetchAllLogs(client, 't', signal));
    dispatcher.dispatch({ type: 'task.log', runId: 'r', taskId: 't', taskKey: 'k', ...line(2) });
    reads[0]?.answer({ items: [line(1)], nextAfterId: null });
    await settle();
    expect(client.getQueryData<LogLine[]>(keys.taskLogs('t'))?.map((l) => l.id)).toEqual([1, 2]);
  });

  it('reads the triggers again after a first read that one fired during', async () => {
    watch(triggerKeys.list, async ({ signal }) => (await fetch('/triggers', { signal })).json());
    dispatcher.dispatch({
      type: 'trigger.fired', triggerId: 'x', ts: at(2), nextFireAt: null,
      firing: { id: 1, triggerId: 'x', firedAt: at(2) },
    } as TriggerFired);
    reads[0]?.answer({ items: [] });
    await vi.advanceTimersByTimeAsync(300);
    expect(reads).toHaveLength(2);
  });

  it('reads a task again when it changed during its first read', () => {
    watch(keys.task('id-k'), async ({ signal }) => (await fetch('/tasks/id-k', { signal })).json());
    dispatcher.dispatch(changed('k', 'RUNNING', 'SUCCEEDED', 1, 2));
    expect(reads).toHaveLength(2);
  });
});

describe('under a constant stream of events', () => {
  /** Mounts a query whose reads take `ms`, and counts those sent and those answered. */
  const watchSlow = (queryKey: QueryKey, ms: number, answer: () => unknown) => {
    const count = { sent: 0, answered: 0 };
    watch(queryKey, ({ signal }) => {
      count.sent++;
      return new Promise((resolve, reject) => {
        const timer = setTimeout(() => {
          count.answered++;
          resolve(answer());
        }, ms);
        signal.addEventListener('abort', () => {
          clearTimeout(timer);
          reject(new DOMException('aborted', 'AbortError'));
        });
      });
    });
    return count;
  };
  const listOf = (id: string, taskCounts: Record<string, number>) => ({
    items: [toRunSummary({ id, workflowName: 'wf', workflowVersion: 1, state: 'RUNNING', createdAt: at(0), finishedAt: null, taskCounts })],
    page: 0, size: 50, total: 1,
  });

  it('reads the runs list a few times, seconds apart, and once more at the end', async () => {
    let taskCounts: Record<string, number> = { READY: 5000 };
    const count = watchSlow(keys.runs(null, 0), 50, () => listOf('r', taskCounts));
    for (let i = 0; i < 1000; i++) {
      dispatcher.dispatch(changed(`k${String(i)}`, 'READY', 'RUNNING', 1, 1));
      await vi.advanceTimersByTimeAsync(10);
    }
    expect(count.sent).toBeGreaterThan(1);
    expect(count.sent).toBeLessThanOrEqual(1 + Math.ceil(10_000 / LIST_CATCH_UP_MS));
    taskCounts = { RUNNING: 5000 };
    await vi.advanceTimersByTimeAsync(LIST_CATCH_UP_MS * 2);
    const atRest = count.sent;
    expect(client.getQueryData<Page<RunSummary>>(keys.runs(null, 0))?.items[0]?.taskCounts).toEqual({ RUNNING: 5000 });
    await vi.advanceTimersByTimeAsync(60_000);
    expect(count.sent).toBe(atRest);
  });

  it('reads once more after a first load, which may miss a run created during it', async () => {
    let ids = ['r'];
    const count = watchSlow(keys.runs(null, 0), 50, () => ({ items: ids.flatMap((id) => listOf(id, {}).items), page: 0, size: 50, total: ids.length }));
    dispatcher.dispatch({ type: 'run.state_changed', runId: 'new', state: 'SUCCEEDED', previousState: 'RUNNING', ts: at(1) });
    await vi.advanceTimersByTimeAsync(60);
    ids = ['new', 'r'];
    await vi.advanceTimersByTimeAsync(60_000);
    expect(client.getQueryData<Page<RunSummary>>(keys.runs(null, 0))?.items.map((r) => r.id)).toEqual(['new', 'r']);
    expect(count.sent).toBe(2);
  });

  it('does not read for a list that left the screen, but marks it out of date', async () => {
    const hidden = keys.runs('other', 0);
    client.setQueryData(hidden, listOf('z', { READY: 1 }));
    const count = watchSlow(keys.runs(null, 0), 50, () => listOf('r', { READY: 5000 }));
    await vi.advanceTimersByTimeAsync(60);
    for (let i = 0; i < 100; i++) {
      dispatcher.dispatch(changed(`k${String(i)}`, 'READY', 'RUNNING', 1, 1));
      await vi.advanceTimersByTimeAsync(10);
    }
    expect(count.sent).toBe(1);
    // An event of a run the hidden list does hold must not make it look current again.
    dispatcher.dispatch({ type: 'run.state_changed', runId: 'z', state: 'SUCCEEDED', previousState: 'RUNNING', ts: at(2) });
    expect(client.getQueryData<Page<RunSummary>>(hidden)?.items[0]?.state).toBe('SUCCEEDED');
    expect(client.getQueryState(hidden)?.isInvalidated).toBe(true);
  });

  it('lets the first load of the dead letters arrive', async () => {
    const count = watchSlow(keys.dlq, 50, () => ({ items: [], total: 1 }));
    for (let i = 0; i < 500; i++) {
      dispatcher.dispatch(changed(`k${String(i)}`, 'RUNNING', 'DEAD', 3, 1));
      await vi.advanceTimersByTimeAsync(20);
    }
    expect(client.getQueryData(keys.dlq)).toEqual({ items: [], total: 1 });
    expect(count.sent - count.answered).toBeLessThanOrEqual(1);
    expect(count.sent).toBeLessThanOrEqual(41);
  });
});

describe('a run read that fails, with the retries of the app', () => {
  const start = (tasks: unknown[]) => {
    client.setQueryData(keys.run('r'), toRunDetail(runBody(tasks)));
    unsubscribes.push(
      new QueryObserver(client, { queryKey: keys.run('r'), queryFn: ({ signal }) => fetchRun(client, 'r', signal), staleTime: 30_000, retry: retryRead }).subscribe(() => undefined),
    );
  };

  it('shows the waiting events, stays out of date and is read again, which closes the gap', async () => {
    start([task('warm-up', 'RUNNING', 1, 1), task('long-sleep', 'PENDING', 0, 0)]);
    dispatcher.resync('r');
    dispatcher.dispatch(changed('long-sleep', 'READY', 'RUNNING', 1, 3));
    for (const wait of [0, 1000, 2000]) {
      await vi.advanceTimersByTimeAsync(wait);
      expect(states()).toEqual(['warm-up RUNNING', 'long-sleep PENDING']);
      reads.at(-1)?.fail();
    }
    await settle();
    expect(reads).toHaveLength(3);
    expect(states()).toEqual(['warm-up RUNNING', 'long-sleep RUNNING']);
    expect(client.getQueryState(keys.run('r'))?.isInvalidated).toBe(true);

    await vi.advanceTimersByTimeAsync(FAILED_RUN_RETRY_MS);
    expect(reads).toHaveLength(4);
    reads[3]?.answer(runBody([task('warm-up', 'SUCCEEDED', 1, 2), task('long-sleep', 'RUNNING', 1, 3)]));
    await settle();
    expect(states()).toEqual(['warm-up SUCCEEDED', 'long-sleep RUNNING']);
    expect(client.getQueryState(keys.run('r'))?.isInvalidated).toBe(false);
  });

  it('gives up a read that hangs, so live updates go on', async () => {
    start([task('warm-up', 'RUNNING', 1, 1)]);
    dispatcher.resync('r');
    dispatcher.dispatch(changed('warm-up', 'RUNNING', 'SUCCEEDED', 1, 2));
    await vi.advanceTimersByTimeAsync(RUN_READ_TIMEOUT_MS - 1);
    expect(states()).toEqual(['warm-up RUNNING']);
    await vi.advanceTimersByTimeAsync(1);
    expect(states()).toEqual(['warm-up SUCCEEDED']);
    await vi.advanceTimersByTimeAsync(FAILED_RUN_RETRY_MS);
    expect(reads).toHaveLength(2);
  });
});

describe('time limits', () => {
  it('lets the read of a large run take longer than a small read may', async () => {
    watchRun();
    await vi.advanceTimersByTimeAsync(RUN_READ_TIMEOUT_MS / 2);
    reads[0]?.answer(runBody([task('warm-up', 'RUNNING', 1, 1)]));
    await settle();
    expect(states()).toEqual(['warm-up RUNNING']);
  });

  it('gives up a small read after 10 s', async () => {
    const read = withTimeLimit(undefined, (signal) => fetch('/runs', { signal }));
    const failure = expect(read).rejects.toThrow('The API did not answer within 10 s.');
    await vi.advanceTimersByTimeAsync(READ_TIMEOUT_MS);
    await failure;
  });
});

describe('runs beyond the one on a run page', () => {
  it('reads a run shown on another page again when its stream opens', () => {
    watchRun();
    dispatcher.resync(null);
    expect(reads.map((r) => r.path)).toEqual(['/api/runs/r', '/api/runs/r']);
  });

  it('keeps the updates of a large run that wait for a frame when a read starts before it', async () => {
    const tasks = (state: string, attempt: number, second: number) => Array.from({ length: 250 }, (_, i) => task(`k${String(i)}`, state, attempt, second));
    client.setQueryData(keys.run('r'), toRunDetail(runBody(tasks('READY', 0, 1))));
    watchRun();
    dispatcher.dispatch(changed('k0', 'READY', 'RUNNING', 1, 3));
    void client.refetchQueries({ queryKey: keys.run('r') });
    dispatcher.dispatch(changed('k1', 'READY', 'RUNNING', 1, 3));
    const before = states();
    await vi.advanceTimersByTimeAsync(100);
    expect(states()).toEqual(before);

    let writes = 0;
    unsubscribes.push(client.getQueryCache().subscribe((e) => {
      if (e.type === 'updated' && e.action.type === 'success' && e.action.manual) writes++;
    }));
    reads[0]?.answer(runBody(tasks('READY', 0, 2)));
    await settle();
    expect(writes).toBe(1);
    expect(client.getQueryData<RunDetail>(keys.run('r'))?.taskCounts).toEqual({ READY: 248, RUNNING: 2 });
  });
});
