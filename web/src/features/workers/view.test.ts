import { describe, expect, it } from 'vitest';
import { toWorkersSnapshot, type WorkersSnapshot } from '../../api/workers';
import { ageMillisOf, countWorkers, groupByState, sortWorkers, toRow, workerRows, workersScreen } from './view';

const T0 = 1_000_000;

const w = (workerId: string, state: string, extra: Record<string, unknown> = {}) => ({
  workerId,
  state,
  kind: workerId.includes(':') ? 'go' : null,
  concurrency: 4,
  runningTasks: 1,
  lastSeenAgoMillis: 2000,
  ...extra,
});

const first = (s: WorkersSnapshot) => {
  const e = s.workers[0];
  if (!e) throw new Error('no worker');
  return e;
};

const snap = (workers: unknown[], extra: Record<string, unknown> = {}): WorkersSnapshot => toWorkersSnapshot({ workers, ...extra }, T0);

describe('ages', () => {
  it('add the time since the read to the age the API gave', () => {
    const e = first(snap([w('a', 'live', { lastSeenAgoMillis: 4200 })]));
    expect(ageMillisOf(e, T0, T0)).toBe(4200);
    expect(ageMillisOf(e, T0, T0 + 3000)).toBe(7200);
    // A clock that went back never makes a worker younger than it was.
    expect(ageMillisOf(e, T0, T0 - 500)).toBe(4200);
  });

  it('are null when the API gave none', () => {
    const e = first(snap([w('a', 'live', { lastSeenAgoMillis: null })]));
    expect(toRow(e, T0, T0 + 10).ageMillis).toBeNull();
  });
});

describe('row flags', () => {
  it('marks all slots busy only for a live worker at its limit', () => {
    const rows = snap([
      w('a', 'live', { concurrency: 2, runningTasks: 2 }),
      w('b', 'live', { concurrency: 2, runningTasks: 1 }),
      w('c', 'lost', { concurrency: 2, runningTasks: 2 }),
    ]).workers.map((e) => toRow(e, T0, T0));
    expect(rows.map((r) => r.allSlotsBusy)).toEqual([true, false, false]);
  });

  it('marks an unknown running count, except on an ended worker', () => {
    const rows = snap([w('a', 'live', { runningTasks: null }), w('b', 'ended', { runningTasks: null }), w('c', 'live')]).workers.map((e) => toRow(e, T0, T0));
    expect(rows.map((r) => r.runningUnknown)).toEqual([true, false, false]);
  });
});

describe('sorting and grouping', () => {
  const s = snap([w('z', 'ended'), w('b', 'lost'), w('m', 'live'), w('a', 'live'), w('q', 'unregistered'), w('a', 'live', { startedAt: '2026-01-01T00:00:00Z' })]);

  it('puts live first, then unregistered, lost, ended, by id inside a state, without touching the input', () => {
    const before = s.workers.map((x) => x.workerId);
    expect(sortWorkers(s.workers).map((x) => [x.state, x.workerId])).toEqual([
      ['live', 'a'],
      ['live', 'a'],
      ['live', 'm'],
      ['unregistered', 'q'],
      ['lost', 'b'],
      ['ended', 'z'],
    ]);
    expect(s.workers.map((x) => x.workerId)).toEqual(before);
  });

  it('groups the non-empty states in order', () => {
    expect(groupByState(workerRows(snap([w('a', 'ended'), w('b', 'live')]), T0)).map((g) => [g.state, g.rows.length])).toEqual([
      ['live', 1],
      ['ended', 1],
    ]);
  });
});

describe('counts', () => {
  it('count states, live kinds, slots, unknown counts and duplicates', () => {
    const c = countWorkers(
      snap([
        w('compose:go-1', 'live', { concurrency: 8, runningTasks: 3 }),
        w('compose:go-2', 'live', { concurrency: 8, runningTasks: null }),
        w('j-1', 'live', { concurrency: 4, runningTasks: 4, duplicateId: true }),
        w('j-1', 'live', { concurrency: 4, runningTasks: 0, duplicateId: true }),
        w('x:y', 'live', { kind: null }),
        w('j-2', 'lost'),
        w('j-3', 'ended'),
      ]).workers,
    );
    expect(c.total).toBe(7);
    expect(c.byState).toEqual({ live: 5, lost: 1, ended: 1, unregistered: 0 });
    expect(c.liveByKind).toEqual({ go: 2, java: 2, other: 1 });
    expect(c.slots).toBe(8 + 8 + 4 + 4 + 4);
    expect(c.busySlots).toBe(3 + 4 + 0 + 1);
    expect(c.unknownRunning).toBe(1);
    expect(c.duplicates).toBe(2);
  });
});

describe('the screen', () => {
  it('is loading before the first read and failed when that read failed', () => {
    expect(workersScreen({ data: undefined, failed: false }, T0)).toEqual({ kind: 'loading' });
    expect(workersScreen({ data: undefined, failed: true }, T0)).toEqual({ kind: 'failed' });
  });

  it('is unsupported when the API has no /workers, even after a later failure', () => {
    expect(workersScreen({ data: null, failed: false }, T0)).toEqual({ kind: 'unsupported' });
    expect(workersScreen({ data: null, failed: true }, T0)).toEqual({ kind: 'unsupported' });
  });

  it('is empty with no workers', () => {
    expect(workersScreen({ data: snap([]), failed: false }, T0)).toEqual({ kind: 'empty', truncated: false, stale: null });
  });

  it('is lost-only when nothing live or unregistered is there, and a list otherwise', () => {
    const lost = workersScreen({ data: snap([w('a', 'lost'), w('b', 'ended')]), failed: false }, T0);
    expect(lost.kind).toBe('lost-only');
    expect(workersScreen({ data: snap([w('a', 'lost'), w('b', 'live')]), failed: false }, T0).kind).toBe('list');
    expect(workersScreen({ data: snap([w('a', 'lost'), w('b', 'unregistered')]), failed: false }, T0).kind).toBe('list');
    expect(workersScreen({ data: snap([w('b', 'ended')]), failed: false }, T0).kind).toBe('list');
  });

  it('keeps the last data when a read fails, with its age counted from the read', () => {
    const s = workersScreen({ data: snap([w('a', 'live')]), failed: true }, T0 + 12_000);
    expect(s).toMatchObject({ kind: 'list', stale: { ageMillis: 12_000 } });
    expect(workersScreen({ data: snap([]), failed: true }, T0 + 500)).toEqual({ kind: 'empty', truncated: false, stale: { ageMillis: 500 } });
  });

  it('carries the truncated flag on every state that has a list', () => {
    expect(workersScreen({ data: snap([w('a', 'live')], { truncated: true }), failed: false }, T0)).toMatchObject({ kind: 'list', truncated: true });
    expect(workersScreen({ data: snap([], { truncated: true }), failed: false }, T0)).toMatchObject({ kind: 'empty', truncated: true });
  });

  it('ages rows by the time since the read', () => {
    const s = workersScreen({ data: snap([w('a', 'live', { lastSeenAgoMillis: 1000 })]), failed: false }, T0 + 5000);
    if (s.kind !== 'list') throw new Error('expected a list');
    expect(s.groups[0]?.rows[0]?.ageMillis).toBe(6000);
  });
});
