import { describe, expect, it } from 'vitest';
import { toRunDetail } from '../api/normalize';
import type { LogLine, Page, RunDetail, RunSummary } from '../api/types';
import type { RunStateChanged, TaskLeaseRenewed, TaskStateChanged } from './eventTypes';
import { parseEvent } from './eventTypes';
import {
  applyLeaseRenewed,
  applyRunStateChanged,
  applyRunStateToList,
  applyTaskEvents,
  applyTaskStateChanged,
  applyTaskStateToList,
  mergeLogLines,
  mergeRunSnapshot,
  progressOf,
} from './merge';

const RUN = 'run-1';
const t = (s: number) => new Date(Date.UTC(2026, 11, 8, 14, 0, s)).toISOString();

function run(): RunDetail {
  return toRunDetail({
    id: RUN,
    workflow: { id: 'wf', name: 'etl-nightly', version: 3 },
    state: 'RUNNING',
    createdAt: t(0),
    tasks: [
      { id: 'a', key: 'extract', handler: 'sleep', state: 'RUNNING', attempt: 1, maxAttempts: 3, updatedAt: t(1), leaseUntil: t(31) },
      { id: 'b', key: 'load', handler: 'echo', state: 'PENDING', attempt: 0, maxAttempts: 3, updatedAt: t(0) },
    ],
    edges: [{ parent: 'extract', child: 'load' }],
  });
}

function changed(over: Partial<TaskStateChanged>): TaskStateChanged {
  return {
    type: 'task.state_changed',
    runId: RUN,
    taskId: 'a',
    taskKey: 'extract',
    state: 'SUCCEEDED',
    previousState: 'RUNNING',
    attempt: 1,
    workerId: 'worker-1',
    leaseUntil: null,
    availableAt: null,
    error: null,
    ts: t(5),
    ...over,
  };
}

describe('applyTaskStateChanged', () => {
  it('moves the task and recounts the run', () => {
    const next = applyTaskStateChanged(run(), changed({}));
    expect(next.tasks[0]).toMatchObject({ state: 'SUCCEEDED', updatedAt: t(5), workerId: 'worker-1' });
    expect(next.taskCounts).toEqual({ SUCCEEDED: 1, PENDING: 1 });
  });

  it('ignores an event older than the snapshot it would overwrite', () => {
    const base = run();
    expect(applyTaskStateChanged(base, changed({ ts: t(0) }))).toBe(base);
  });

  it('applies the same event twice without changing the result', () => {
    const once = applyTaskStateChanged(run(), changed({}));
    const twice = applyTaskStateChanged(once, changed({}));
    expect(twice.tasks).toEqual(once.tasks);
    expect(twice.taskCounts).toEqual(once.taskCounts);
  });

  it('finds the task by key when the event carries no id', () => {
    const next = applyTaskStateChanged(run(), changed({ taskId: '', taskKey: 'load', state: 'READY', previousState: 'PENDING' }));
    expect(next.tasks[1]?.state).toBe('READY');
  });

  it('leaves other runs and unknown tasks alone', () => {
    const base = run();
    expect(applyTaskStateChanged(base, changed({ runId: 'other' }))).toBe(base);
    expect(applyTaskStateChanged(base, changed({ taskId: 'zz', taskKey: 'zz' }))).toBe(base);
  });

  it('starts a lease window when a new attempt is claimed', () => {
    const retry = applyTaskStateChanged(run(), changed({ state: 'READY', attempt: 1, availableAt: t(8) }));
    const claimed = applyTaskStateChanged(retry, changed({ state: 'RUNNING', previousState: 'READY', attempt: 2, leaseUntil: t(39), ts: t(9) }));
    expect(claimed.tasks[0]).toMatchObject({ attempt: 2, leaseUntil: t(39), leaseRenewedAt: t(9), startedAt: t(9) });
  });
});

describe('applyLeaseRenewed', () => {
  const renewed = (leaseUntil: string): TaskLeaseRenewed => ({
    type: 'task.lease_renewed',
    runId: RUN,
    taskId: 'a',
    taskKey: 'extract',
    workerId: 'worker-1',
    leaseUntil,
    ts: t(11),
  });

  it('moves the lease forward and records the heartbeat', () => {
    const next = applyLeaseRenewed(run(), renewed(t(41)));
    expect(next.tasks[0]).toMatchObject({ leaseUntil: t(41), leaseRenewedAt: t(11) });
  });

  it('never moves the lease backwards or touches a task that is not running', () => {
    const base = run();
    expect(applyLeaseRenewed(base, renewed(t(20)))).toBe(base);
    const done = applyTaskStateChanged(base, changed({}));
    expect(applyLeaseRenewed(done, renewed(t(60)))).toBe(done);
  });
});

describe('run state', () => {
  const finished: RunStateChanged = { type: 'run.state_changed', runId: RUN, state: 'SUCCEEDED', previousState: 'RUNNING', ts: t(20) };

  it('marks the run finished', () => {
    expect(applyRunStateChanged(run(), finished)).toMatchObject({ state: 'SUCCEEDED', finishedAt: t(20) });
  });

  it('updates the list row, and reports runs the list has not seen', () => {
    const page: Page<RunSummary> = {
      items: [{ id: RUN, workflowName: 'etl-nightly', workflowVersion: 3, state: 'RUNNING', createdAt: t(0), finishedAt: null, taskCounts: { RUNNING: 1, PENDING: 1 } }],
      page: 0,
      size: 50,
      total: 1,
    };
    expect(applyRunStateToList(page, finished).page.items[0]).toMatchObject({ state: 'SUCCEEDED', finishedAt: t(20) });
    expect(applyRunStateToList(page, { ...finished, runId: 'new' }).known).toBe(false);

    const moved = applyTaskStateToList(page, changed({}));
    expect(moved.page.items[0]?.taskCounts).toEqual({ SUCCEEDED: 1, PENDING: 1 });
    // A transition from a state the row never counted would drift: left for the next refetch.
    const stale = applyTaskStateToList(moved.page, changed({ previousState: 'READY', state: 'RUNNING' }));
    expect(stale.page).toBe(moved.page);
  });
});

describe('mergeRunSnapshot', () => {
  it('keeps tasks the stream has already moved past a slower snapshot', () => {
    const live = applyTaskStateChanged(run(), changed({}));
    const snapshot = run(); // fetched before the event landed
    const merged = mergeRunSnapshot(live, snapshot);
    expect(merged.tasks[0]?.state).toBe('SUCCEEDED');
    expect(merged.taskCounts).toEqual({ SUCCEEDED: 1, PENDING: 1 });
  });

  const withTask = (base: RunDetail, id: string, patch: Partial<RunDetail['tasks'][number]>): RunDetail => {
    const tasks = base.tasks.map((x) => (x.id === id ? { ...x, ...patch } : x));
    return { ...base, tasks };
  };

  it('event first, older snapshot second: keeps a retry the snapshot has not seen', () => {
    // Attempt 1 failed and went back to READY (event at t6); the snapshot was read while it ran.
    const live = withTask(run(), 'a', { state: 'READY', attempt: 1, updatedAt: t(6) });
    const snapshot = withTask(run(), 'a', { state: 'RUNNING', attempt: 1, updatedAt: t(3) });
    expect(mergeRunSnapshot(live, snapshot).tasks[0]).toMatchObject({ state: 'READY', attempt: 1 });
  });

  it('snapshot further along but stamped earlier (clocks disagree): the snapshot wins', () => {
    // The cache holds RUNNING from an event at t5; the next event was missed. The snapshot's
    // row says SUCCEEDED but carries the transaction start time, t4.
    const live = withTask(run(), 'a', { state: 'RUNNING', attempt: 1, updatedAt: t(5) });
    const snapshot = withTask(run(), 'a', { state: 'SUCCEEDED', attempt: 1, updatedAt: t(4) });
    const merged = mergeRunSnapshot(live, snapshot);
    expect(merged.tasks[0]?.state).toBe('SUCCEEDED');
    expect(merged.taskCounts).toEqual({ SUCCEEDED: 1, PENDING: 1 });
  });

  it('a requeue resets progress and the newer snapshot wins', () => {
    const live = withTask(run(), 'a', { state: 'DEAD', attempt: 3, updatedAt: t(5) });
    const snapshot = withTask(run(), 'a', { state: 'READY', attempt: 0, updatedAt: t(9) });
    expect(mergeRunSnapshot(live, snapshot).tasks[0]).toMatchObject({ state: 'READY', attempt: 0 });
  });

  it('orders a task life monotonically until a requeue', () => {
    const life = [
      { state: 'PENDING', attempt: 0 },
      { state: 'READY', attempt: 0 },
      { state: 'RUNNING', attempt: 1 },
      { state: 'READY', attempt: 1 },
      { state: 'RUNNING', attempt: 2 },
      { state: 'SUCCEEDED', attempt: 2 },
    ] as const;
    const values = life.map((x) => progressOf(x));
    expect([...values].sort((a, b) => a - b)).toEqual(values);
    expect(new Set(values).size).toBe(values.length);
  });

  it('takes the snapshot where it is newer', () => {
    const fresh = toRunDetail({ ...run(), tasks: run().tasks.map((x) => (x.id === 'b' ? { ...x, state: 'READY', updatedAt: t(9) } : x)) });
    expect(mergeRunSnapshot(run(), fresh).tasks[1]?.state).toBe('READY');
    expect(mergeRunSnapshot(undefined, fresh)).toBe(fresh);
  });
});

describe('mergeLogLines', () => {
  const line = (id: number): LogLine => ({ id, attempt: 1, ts: t(id), level: 'INFO', message: `line ${id}` });

  it('appends live lines and drops duplicates from a REST page', () => {
    const a = mergeLogLines(undefined, [line(2), line(1)]);
    expect(a.map((l) => l.id)).toEqual([1, 2]);
    const b = mergeLogLines(a, [line(3)]);
    expect(b.map((l) => l.id)).toEqual([1, 2, 3]);
    expect(mergeLogLines(b, [line(2), line(3)])).toBe(b);
    expect(mergeLogLines(b, [line(0)]).map((l) => l.id)).toEqual([0, 1, 2, 3]);
  });
});

describe('parseEvent', () => {
  it('reads a state change and rejects junk', () => {
    const e = parseEvent('task.state_changed', JSON.stringify({ runId: RUN, taskId: 'a', taskKey: 'extract', state: 'RUNNING', previousState: 'READY', attempt: 2, ts: t(3) }));
    expect(e).toMatchObject({ type: 'task.state_changed', state: 'RUNNING', attempt: 2 });
    expect(parseEvent('task.state_changed', '{bad')).toBeNull();
    expect(parseEvent('task.state_changed', JSON.stringify({ runId: RUN, state: 'NOPE' }))).toBeNull();
    expect(parseEvent('run.finished', JSON.stringify({ runId: RUN, state: 'FAILED', ts: t(4) }))).toMatchObject({ type: 'run.state_changed', state: 'FAILED' });
  });
});

describe('applyTaskEvents', () => {
  const events = [
    changed({ ts: t(0) }),
    { type: 'task.lease_renewed', runId: RUN, taskId: 'a', taskKey: 'extract', workerId: 'worker-1', leaseUntil: t(41), ts: t(4) } satisfies TaskLeaseRenewed,
    changed({}),
    changed({ taskId: 'b', taskKey: 'load', state: 'READY', previousState: 'PENDING', attempt: 0, ts: t(5) }),
    changed({ taskId: '', taskKey: 'load', state: 'RUNNING', previousState: 'READY', ts: t(6) }),
    changed({ taskId: 'x', taskKey: 'unknown', ts: t(7) }),
  ];

  it('ends where the events one by one end, and hands back those of unknown tasks', () => {
    const missing: TaskStateChanged[] = [];
    const base = run();
    const batch = applyTaskEvents(base, events, (e) => missing.push(e));
    expect(batch).toEqual(events.reduce((r, e) => applyTaskEvents(r, [e]), base));
    expect(batch.taskCounts).toEqual({ SUCCEEDED: 1, RUNNING: 1 });
    expect(missing.map((e) => e.taskKey)).toEqual(['unknown']);
    expect(base).toEqual(run());
  });

  it('returns the same run when no event applies', () => {
    const base = run();
    expect(applyTaskEvents(base, [changed({ ts: t(0) }), changed({ taskId: 'x', taskKey: 'unknown' })])).toBe(base);
  });
});
