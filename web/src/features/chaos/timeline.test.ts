import { describe, expect, it } from 'vitest';
import type { RunDetail, RunTask } from '../../api/types';
import type { RunStateChanged, TaskLeaseRenewed, TaskStateChanged } from '../../events/eventTypes';
import { parseEvent } from '../../events/eventTypes';
import { EMPTY_JOURNAL, isWatching, recordInjection, recordRunEvent, recordStreamInjection, type Journal } from './journal';
import { deriveTimeline, formatSpan, layoutTimeline } from './timeline';

const RUN = 'run-1';
const T0 = Date.parse('2026-12-08T14:02:15.000Z');
const at = (seconds: number) => new Date(T0 + seconds * 1000).toISOString();

function task(over: Partial<RunTask>): RunTask {
  return {
    id: 't-sleep',
    key: 'long-sleep',
    handler: 'sleep',
    state: 'RUNNING',
    attempt: 1,
    maxAttempts: 3,
    workerId: 'worker-1',
    leaseUntil: at(26),
    availableAt: null,
    error: null,
    idempotencyKey: null,
    createdAt: null,
    updatedAt: at(-10),
    startedAt: at(-10),
    finishedAt: null,
    leaseRenewedAt: at(-4),
    fanOut: null,
    ...over,
  };
}

function run(tasks: RunTask[], over: Partial<RunDetail> = {}): RunDetail {
  return {
    id: RUN,
    workflow: { id: 'w', name: 'chaos-demo', version: 1 },
    state: 'RUNNING',
    params: null,
    createdAt: at(-20),
    finishedAt: null,
    taskCounts: {},
    tasks,
    edges: [],
    fanOuts: [],
    ...over,
  };
}

const changed = (over: Partial<TaskStateChanged>): TaskStateChanged => ({
  type: 'task.state_changed',
  runId: RUN,
  taskId: 't-sleep',
  taskKey: 'long-sleep',
  state: 'READY',
  previousState: 'RUNNING',
  attempt: 1,
  workerId: null,
  leaseUntil: null,
  availableAt: null,
  error: null,
  ts: at(0),
  ...over,
});

const finished = (seconds: number, state = 'SUCCEEDED'): RunStateChanged => ({ type: 'run.state_changed', runId: RUN, state, previousState: 'RUNNING', ts: at(seconds) });

/** A worker kill as the page records it, followed by what the stream reports. */
function killJournal(now: number): Journal {
  let j = recordInjection(EMPTY_JOURNAL, {
    kind: 'worker.kill',
    target: 'worker-1',
    seconds: null,
    ts: at(0),
    source: 'local',
    runs: [run([task({})])],
    runId: RUN,
  });
  j = recordRunEvent(j, changed({ ts: at(29), error: 'lease expired on worker worker-1 during attempt 1' }), now);
  j = recordRunEvent(j, changed({ state: 'RUNNING', previousState: 'READY', attempt: 2, workerId: 'worker-2', ts: at(32) }), now);
  j = recordRunEvent(j, changed({ state: 'SUCCEEDED', previousState: 'RUNNING', attempt: 2, workerId: 'worker-2', ts: at(50) }), now);
  j = recordRunEvent(j, finished(50.4), now);
  return j;
}

describe('chaos journal', () => {
  it('freezes the tasks the killed worker held, and only those', () => {
    const j = recordInjection(EMPTY_JOURNAL, {
      kind: 'worker.kill',
      target: 'worker-1',
      seconds: null,
      ts: at(0),
      source: 'local',
      runs: [run([task({}), task({ id: 'other', key: 'other', workerId: 'worker-2' })])],
      runId: RUN,
    });
    const entry = j[0];
    expect(entry?.type === 'chaos' && entry.held.map((h) => h.taskKey)).toEqual(['long-sleep']);
    expect(entry?.type === 'chaos' && entry.runIds).toEqual([RUN]);
  });

  it('merges the stream copy of an injection into the local one and keeps the server clock', () => {
    const local = recordInjection(EMPTY_JOURNAL, {
      kind: 'worker.kill',
      target: 'worker-1',
      seconds: null,
      ts: at(0.4),
      source: 'local',
      runs: [run([task({})])],
      runId: RUN,
    });
    const merged = recordStreamInjection(local, { type: 'chaos.injected', id: null, kind: 'worker.kill', target: 'worker-1', seconds: null, ts: at(0) }, []);
    expect(merged).toHaveLength(1);
    const entry = merged[0];
    expect(entry?.type === 'chaos' && entry.ts).toBe(at(0));
    expect(entry?.type === 'chaos' && entry.held).toHaveLength(1);
  });

  it('treats the 202 answer and the stream event with the same id as one action, whichever lands first', () => {
    const stream = recordStreamInjection(EMPTY_JOURNAL, { type: 'chaos.injected', id: '12', kind: 'worker.kill', target: 'worker-1', seconds: null, ts: at(0) }, [run([task({})])]);
    const both = recordInjection(stream, { kind: 'worker.kill', target: 'worker-1', seconds: null, ts: at(0), eventId: '12', source: 'local', runs: [], runId: RUN });
    expect(both).toHaveLength(1);
    // A later action against the same worker is a new entry, however close in time.
    const again = recordInjection(both, { kind: 'worker.kill', target: 'worker-1', seconds: null, ts: at(3), eventId: '13', source: 'local', runs: [], runId: RUN });
    expect(again).toHaveLength(2);
  });

  it('keeps run events only while an injection is being watched', () => {
    const quiet = recordRunEvent(EMPTY_JOURNAL, finished(1), T0);
    expect(quiet).toBe(EMPTY_JOURNAL);
    const watching = recordStreamInjection(EMPTY_JOURNAL, { type: 'chaos.injected', id: null, kind: 'database.stall', target: 'task_instance', seconds: 5, ts: at(0) }, []);
    expect(isWatching(watching, T0 + 60_000)).toBe(true);
    expect(isWatching(watching, T0 + 11 * 60_000)).toBe(false);
  });

  it('parses chaos.injected from the stream even though it carries no run', () => {
    expect(parseEvent('chaos.injected', JSON.stringify({ id: 7, kind: 'database.stall', target: 'task_instance', seconds: 5, ts: at(0) }))).toEqual({
      type: 'chaos.injected',
      id: '7',
      kind: 'database.stall',
      target: 'task_instance',
      seconds: 5,
      ts: at(0),
    });
    expect(parseEvent('chaos.injected', JSON.stringify({ kind: 'reboot', ts: at(0) }))).toBeNull();
  });
});

describe('recovery timeline', () => {
  it('measures each step of a kill: lease, reclaim, new claim and the end of the run', () => {
    const now = T0 + 60_000;
    const t = deriveTimeline(killJournal(now), RUN, undefined, now);
    expect(t).not.toBeNull();
    if (!t) return;
    expect(t.stops.map((s) => s.kind)).toEqual(['heartbeat', 'kill', 'lease', 'reclaim', 'claim', 'finish']);
    const stat = (key: string) => t.stats.find((s) => s.key === key)?.value;
    expect(stat('detect')).toBe(29_000);
    expect(stat('reclaim-claim')).toBe(3_000);
    expect(stat('recover')).toBe(32_000);
    expect(stat('finish')).toBe(50_400);
    expect(t.stops.find((s) => s.kind === 'lease')).toMatchObject({ at: T0 + 26_000, inferred: true, detail: '26 s after the kill' });
    expect(t.stops.find((s) => s.kind === 'claim')?.title).toBe('worker-2 claims it');
    expect(t.bracket?.label).toBe('from kill to a new claim: 32 s');
    expect(t.finished).toBe(true);
  });

  it('says so when the restarted worker itself claims the task again', () => {
    const now = T0 + 60_000;
    let j = recordInjection(EMPTY_JOURNAL, { kind: 'worker.kill', target: 'worker-1', seconds: null, ts: at(0), source: 'local', runs: [run([task({})])], runId: RUN });
    j = recordRunEvent(j, changed({ ts: at(30) }), now);
    j = recordRunEvent(j, changed({ state: 'RUNNING', previousState: 'READY', attempt: 2, workerId: 'worker-1', ts: at(31) }), now);
    expect(deriveTimeline(j, RUN, undefined, now)?.stops.find((s) => s.kind === 'claim')?.title).toBe('Restarted worker claims it');
  });

  it('shows the lease as upcoming while the worker is dead but not yet detected', () => {
    const now = T0 + 10_000;
    const j = recordInjection(EMPTY_JOURNAL, { kind: 'worker.kill', target: 'worker-1', seconds: null, ts: at(0), source: 'local', runs: [run([task({})])], runId: RUN });
    const t = deriveTimeline(j, RUN, undefined, now);
    const lease = t?.stops.find((s) => s.kind === 'lease');
    expect(lease).toMatchObject({ upcoming: true, title: 'Lease runs out', detail: 'in 16 s' });
    expect(t?.stats.every((s) => s.value === null)).toBe(true);
    expect(t?.finished).toBe(false);
  });

  it('moves the deadline when the worker squeezed out one more heartbeat', () => {
    const now = T0 + 60_000;
    let j = recordInjection(EMPTY_JOURNAL, { kind: 'worker.kill', target: 'worker-1', seconds: null, ts: at(0), source: 'local', runs: [run([task({})])], runId: RUN });
    const renewed: TaskLeaseRenewed = { type: 'task.lease_renewed', runId: RUN, taskId: 't-sleep', taskKey: 'long-sleep', workerId: 'worker-1', leaseUntil: at(28), ts: at(0.2) };
    j = recordRunEvent(j, renewed, now);
    j = recordRunEvent(j, changed({ ts: at(31) }), now);
    expect(deriveTimeline(j, RUN, undefined, now)?.stops.find((s) => s.kind === 'lease')?.at).toBe(T0 + 28_000);
  });

  it('marks a reclaim on the last attempt as dead-lettered', () => {
    const now = T0 + 60_000;
    let j = recordInjection(EMPTY_JOURNAL, {
      kind: 'worker.kill',
      target: 'worker-1',
      seconds: null,
      ts: at(0),
      source: 'local',
      runs: [run([task({ attempt: 3 })])],
      runId: RUN,
    });
    j = recordRunEvent(j, changed({ state: 'DEAD', attempt: 3, ts: at(30) }), now);
    j = recordRunEvent(j, finished(30, 'FAILED'), now);
    const t = deriveTimeline(j, RUN, undefined, now);
    expect(t?.stops.map((s) => s.kind)).toEqual(['heartbeat', 'kill', 'lease', 'dead', 'finish']);
    expect(t?.stops.at(-1)?.title).toBe('Run failed');
    expect(t?.bracket).toBeNull();
  });

  it('falls back to the refetched run when the stream missed the new claim', () => {
    const now = T0 + 60_000;
    let j = recordInjection(EMPTY_JOURNAL, { kind: 'worker.kill', target: 'worker-1', seconds: null, ts: at(0), source: 'local', runs: [run([task({})])], runId: RUN });
    j = recordRunEvent(j, changed({ ts: at(30) }), now);
    const refetched = run([task({ attempt: 2, workerId: 'worker-2', startedAt: at(33) })]);
    const t = deriveTimeline(j, RUN, refetched, now);
    expect(t?.stats.find((s) => s.key === 'recover')?.value).toBe(33_000);
  });

  it('says so when the killed worker held nothing of this run', () => {
    const j = recordInjection(EMPTY_JOURNAL, { kind: 'worker.kill', target: 'worker-9', seconds: null, ts: at(0), source: 'local', runs: [run([task({})])], runId: RUN });
    const t = deriveTimeline(j, RUN, undefined, T0 + 5000);
    expect(t?.stops.map((s) => s.kind)).toEqual(['kill']);
    expect(t?.note).toMatch(/worker-9 held no task of this run/);
  });

  it('follows a database stall to the next claim and counts failed attempts', () => {
    const now = T0 + 30_000;
    let j = recordStreamInjection(
      EMPTY_JOURNAL,
      { type: 'chaos.injected', id: null, kind: 'database.stall', target: 'task_instance', seconds: 5, ts: at(0) },
      [run([task({})])],
    );
    j = recordRunEvent(j, changed({ ts: at(5.2), error: 'connection lost' }), now);
    j = recordRunEvent(j, changed({ state: 'RUNNING', previousState: 'READY', attempt: 2, workerId: 'worker-2', ts: at(6.1) }), now);
    const t = deriveTimeline(j, RUN, undefined, now);
    expect(t?.stops.map((s) => s.kind)).toEqual(['stall', 'stall-end', 'retry', 'claim']);
    expect(t?.stats.map((s) => s.value)).toEqual([5000, 6100, 1, null]);
    expect(t?.bracket?.label).toBe('from stall to the next claim: 6.1 s');
  });

  it('is empty for a run no injection touched', () => {
    expect(deriveTimeline(killJournal(T0), 'another-run', undefined, T0)).toBeNull();
  });
});

describe('timeline layout', () => {
  it('keeps stops in time order, at least a label apart, and puts now between reached and upcoming stops', () => {
    const now = T0 + 10_000;
    const j = recordInjection(EMPTY_JOURNAL, { kind: 'worker.kill', target: 'worker-1', seconds: null, ts: at(0), source: 'local', runs: [run([task({})])], runId: RUN });
    const t = deriveTimeline(j, RUN, undefined, now);
    if (!t) throw new Error('no timeline');
    const layout = layoutTimeline(t, 1240, now);
    const xs = layout.stops.map((s) => s.x);
    for (let i = 1; i < xs.length; i++) expect((xs[i] ?? 0) - (xs[i - 1] ?? 0)).toBeGreaterThanOrEqual(100);
    const kill = layout.stops.find((s) => s.stop.kind === 'kill');
    const lease = layout.stops.find((s) => s.stop.kind === 'lease');
    expect(layout.now && kill && lease && layout.now.x > kill.x && layout.now.x < lease.x).toBe(true);
    // Neighbours alternate sides so their labels never overlap.
    expect(layout.stops.map((s) => s.side)).toEqual(['above', 'below', 'above']);
    expect(layout.width).toBe(1240);
  });

  it('drops the now marker once the run has finished and scrolls rather than squeezes', () => {
    const now = T0 + 60_000;
    const t = deriveTimeline(killJournal(now), RUN, undefined, now);
    if (!t) throw new Error('no timeline');
    const layout = layoutTimeline(t, 500, now);
    expect(layout.now).toBeNull();
    expect(layout.width).toBeGreaterThan(500);
    expect(layout.dotted).toBeNull();
    expect(layout.bracket && layout.bracket.to > layout.bracket.from).toBe(true);
  });
});

describe('formatSpan', () => {
  it('reads like the numerals in the design', () => {
    expect(formatSpan(840)).toBe('840 ms');
    expect(formatSpan(3240)).toBe('3.2 s');
    expect(formatSpan(2000)).toBe('2 s');
    expect(formatSpan(26_900)).toBe('26 s');
    expect(formatSpan(65_000)).toBe('1 min 05 s');
    expect(formatSpan(Number.NaN)).toBe('—');
  });
});
