import { describe, expect, it } from 'vitest';
import { toWorkersSnapshot, type WorkersSnapshot } from '../../api/workers';
import { announcement, countWorkers, filterOptions, filterRows, handlerCoverage, isOld, OLD_AFTER_MS, workersScreen, workersView, type WorkersView } from './view';

const T0 = Date.parse('2026-12-14T10:00:00Z');

const w = (workerId: string, state: string, extra: Record<string, unknown> = {}) => ({
  workerId,
  state,
  kind: workerId.includes(':') ? 'go' : 'java',
  concurrency: 4,
  runningTasks: 1,
  handlers: ['echo', 'sleep'],
  startedAt: '2026-12-14T09:00:00Z',
  lastSeenAgoMillis: 2000,
  ...extra,
});

const snap = (workers: unknown[], extra: Record<string, unknown> = {}): WorkersSnapshot =>
  toWorkersSnapshot({ sampledAt: '2026-12-14T10:00:00Z', workers, ...extra }, T0);

const view = (workers: unknown[], extra?: Record<string, unknown>): WorkersView => workersView(snap(workers, extra));

const order = (v: WorkersView) => v.rows.map((r) => `${r.state} ${r.workerId}`);

const rowOf = (v: WorkersView, workerId: string) => {
  const row = v.rows.find((r) => r.workerId === workerId);
  if (!row) throw new Error(`no row of ${workerId}`);
  return row;
};

describe('the order of the list', () => {
  it('is lost, unregistered, live with a warning, live, ended', () => {
    const v = view([
      w('a', 'live'),
      w('b', 'ended'),
      w('c', 'live', { handlers: ['echo'] }),
      w('d', 'unregistered'),
      w('z', 'live', { duplicateId: true }),
      w('z', 'live', { duplicateId: true, startedAt: '2026-12-14T08:00:00Z' }),
      w('e', 'lost'),
    ]);
    expect(order(v)).toEqual(['lost e', 'unregistered d', 'live z', 'live z', 'live c', 'live a', 'ended b']);
    // Two processes with one id: the older one first, each with a key of its own.
    expect(v.rows[2]?.startedAt).toBe('2026-12-14T08:00:00Z');
    expect(new Set(v.rows.map((r) => r.key)).size).toBe(7);
  });

  it('puts the latest heard lost worker and the latest ended one first', () => {
    const v = view([
      w('a', 'lost', { lastSeenAgoMillis: 90_000 }),
      w('b', 'lost', { lastSeenAgoMillis: 60_000 }),
      w('c', 'lost', { lastSeenAgoMillis: null }),
      w('d', 'ended', { endedAt: '2026-12-14T09:50:00Z' }),
      w('e', 'ended', { endedAt: '2026-12-14T09:55:00Z' }),
    ]);
    expect(order(v)).toEqual(['lost b', 'lost a', 'lost c', 'ended e', 'ended d']);
  });

  it('reads numbers in an id as numbers, and never sorts by load', () => {
    const v = view([w('go-10', 'live', { runningTasks: 4 }), w('go-2', 'live', { runningTasks: 0 }), w('go-1', 'live', { runningTasks: 2 })]);
    expect(order(v)).toEqual(['live go-1', 'live go-2', 'live go-10']);
  });
});

describe('times', () => {
  it('are measured on the clock of the server', () => {
    const v = workersView(toWorkersSnapshot({ sampledAt: '2026-12-14T10:00:00Z', workers: [w('a', 'live'), w('b', 'ended', { endedAt: '2026-12-14T09:58:00Z' })] }, T0 + 3_600_000));
    expect(rowOf(v, 'a').upMillis).toBe(3_600_000);
    expect(rowOf(v, 'b').endedAgoMillis).toBe(120_000);
  });

  it('are null when the API gave none, and never negative', () => {
    expect(rowOf(view([w('a', 'live', { startedAt: null })]), 'a').upMillis).toBeNull();
    expect(rowOf(view([w('a', 'live', { startedAt: 'yesterday' })]), 'a').upMillis).toBeNull();
    expect(rowOf(view([w('a', 'live', { startedAt: '2026-12-14T11:00:00Z' })]), 'a').upMillis).toBe(0);
  });
});

describe('row flags', () => {
  it('a live worker is full at its limit and above it', () => {
    const v = view([
      w('a', 'live', { runningTasks: 4 }),
      w('b', 'live', { runningTasks: 5 }),
      w('c', 'live', { runningTasks: 3 }),
      w('d', 'live', { runningTasks: null }),
      w('e', 'lost', { runningTasks: 4 }),
    ]);
    expect(v.rows.filter((r) => r.full).map((r) => r.workerId)).toEqual(['a', 'b']);
  });

  it('processes that share an id are full together only', () => {
    const twins = (runningTasks: number) => view([w('a', 'live', { runningTasks, duplicateId: true }), w('a', 'live', { runningTasks, duplicateId: true, startedAt: null })]);
    expect(twins(4).rows.map((r) => [r.processes, r.full])).toEqual([
      [2, false],
      [2, false],
    ]);
    expect(twins(8).counts.full).toBe(2);
    // The other process is in the part of the list that was cut.
    expect(rowOf(view([w('a', 'live', { duplicateId: true })], { truncated: true }), 'a').processes).toBe(2);
  });

  it('a process that is gone is counted with the live or the newer one of its id', () => {
    const v = view([
      w('a', 'live'),
      w('a', 'lost', { startedAt: '2026-12-14T09:30:00Z' }),
      w('b', 'lost', { startedAt: '2026-12-14T09:30:00Z' }),
      w('b', 'lost', { startedAt: '2026-12-14T09:10:00Z' }),
      w('b', 'ended', { startedAt: '2026-12-14T09:20:00Z' }),
      w('c', 'unregistered'),
    ]);
    const of = (id: string) => v.rows.filter((r) => r.workerId === id).map((r) => [r.startedAt?.slice(11, 16), r.countedWith]);
    expect(of('a')).toEqual([
      ['09:30', 'live'],
      ['09:00', null],
    ]);
    expect(of('b')).toEqual([
      ['09:10', 'newer'],
      ['09:30', null],
      ['09:20', 'newer'],
    ]);
    expect(of('c')[0]?.[1]).toBeNull();
  });
});

describe('counts', () => {
  it('count the running tasks once per worker id, and no more than there are slots', () => {
    const c = countWorkers(
      snap([
        w('compose:go-1', 'live', { concurrency: 8, runningTasks: 3 }),
        w('compose:go-2', 'live', { concurrency: 8, runningTasks: 9 }),
        w('j-1', 'live', { concurrency: 4, runningTasks: 6, duplicateId: true }),
        w('j-1', 'live', { concurrency: 4, runningTasks: 6, duplicateId: true }),
        w('j-2', 'lost', { concurrency: 5, runningTasks: 2 }),
        w('j-3', 'ended'),
        w('j-4', 'unregistered', { concurrency: null, runningTasks: 2 }),
      ]).workers,
    );
    expect(c).toEqual({
      total: 7,
      byState: { live: 4, lost: 1, ended: 1, unregistered: 1 },
      lostWorkers: 1,
      endedWorkers: 1,
      slots: 24,
      busySlots: 3 + 8 + 6,
      loadUnknown: false,
      lostSlots: 5,
      unregisteredTasks: 2,
      full: 1,
    });
  });

  it('say when the running tasks were not counted, also with nobody live', () => {
    expect(countWorkers(snap([w('a', 'live', { runningTasks: null })]).workers).loadUnknown).toBe(true);
    expect(countWorkers(snap([w('a', 'lost', { runningTasks: null })]).workers).loadUnknown).toBe(true);
    expect(countWorkers(snap([w('a', 'lost')]).workers).loadUnknown).toBe(false);
  });

  it('take a worker that crashed three times as one lost worker, with the slots of its last process', () => {
    const c = countWorkers(
      snap([
        w('a', 'lost', { startedAt: '2026-12-14T09:10:00Z', concurrency: 4 }),
        w('a', 'lost', { startedAt: '2026-12-14T09:30:00Z', concurrency: 8 }),
        w('a', 'lost', { startedAt: '2026-12-14T09:20:00Z', concurrency: 4 }),
        w('a', 'ended', { startedAt: '2026-12-14T09:00:00Z' }),
        w('b', 'ended'),
        w('b', 'ended', { startedAt: '2026-12-14T08:00:00Z' }),
      ]).workers,
    );
    expect(c).toMatchObject({ byState: { lost: 3, ended: 3 }, lostWorkers: 1, endedWorkers: 1, lostSlots: 8 });
  });
});

describe('handlers', () => {
  const coverage = (workers: unknown[]) => handlerCoverage(snap(workers).workers);

  it('are covered only when every live worker has them; gaps come first', () => {
    const h = coverage([
      w('a', 'live', { handlers: ['sleep', 'echo', 'report'] }),
      w('b', 'live', { handlers: ['sleep', 'echo'] }),
      w('c', 'lost', { handlers: ['invoice', 'echo'] }),
    ]);
    expect(h.items.map((i) => [i.name, i.status, i.have, i.missingOn])).toEqual([
      ['invoice', 'none', 0, ['a', 'b']],
      ['report', 'some', 1, ['b']],
      ['echo', 'all', 2, []],
      ['sleep', 'all', 2, []],
    ]);
    expect(h).toMatchObject({ live: 2, covered: 2, gaps: 2, lacking: 2, cut: 0 });
  });

  it('have no count when nobody is live', () => {
    const h = coverage([w('c', 'lost'), w('d', 'ended', { handlers: ['old'] })]);
    expect(h.items.map((i) => [i.name, i.status])).toEqual([
      ['echo', 'idle'],
      ['old', 'idle'],
      ['sleep', 'idle'],
    ]);
    expect(h).toMatchObject({ live: 0, covered: 0, gaps: 0 });
  });

  it('are not missing on a worker whose list the API cut', () => {
    const cut = w('b', 'live', { handlers: ['echo'], handlerCount: 63 });
    const h = coverage([w('a', 'live'), cut]);
    expect(h.items.map((i) => [i.name, i.status, i.missingOn, i.unsure])).toEqual([
      ['sleep', 'unsure', [], 1],
      ['echo', 'all', [], 0],
    ]);
    expect(h).toMatchObject({ gaps: 0, lacking: 0, cut: 62 });
    // A third worker that lists all it has does lack it.
    expect(coverage([w('a', 'live'), cut, w('c', 'live', { handlers: ['echo'] })]).items[0]).toMatchObject({ name: 'sleep', status: 'some', missingOn: ['c'] });
    // Nobody lists it: no single worker is the odd one out.
    const nobody = view([w('a', 'live'), cut, w('c', 'lost', { handlers: ['invoice'] })]);
    expect(nobody.handlers.items[0]).toMatchObject({ name: 'invoice', status: 'none', have: 0, missing: 1, unsure: 1 });
    expect(rowOf(nobody, 'a').lacks).toEqual([]);
  });

  it('a row lacks what another live worker has, not what no live worker has', () => {
    const v = view([w('a', 'live', { handlers: ['echo', 'report'] }), w('b', 'live', { handlers: ['echo'] }), w('c', 'lost', { handlers: ['invoice'] })]);
    expect(rowOf(v, 'b')).toMatchObject({ lackCount: 1, lacks: ['report'] });
    expect(rowOf(v, 'a')).toMatchObject({ lackCount: 0, lacks: [] });
    expect(rowOf(v, 'c')).toMatchObject({ lackCount: 0, lacks: [] });
  });

  it('counts all a worker lacks and names the first ten', () => {
    const names = Array.from({ length: 14 }, (_, i) => `h${String(i + 1)}`);
    const v = view([w('a', 'live', { handlers: names }), w('b', 'live', { handlers: ['h3'] })]);
    expect(rowOf(v, 'b').lackCount).toBe(13);
    expect(rowOf(v, 'b').lacks).toEqual(['h1', 'h2', 'h4', 'h5', 'h6', 'h7', 'h8', 'h9', 'h10', 'h11']);
  });

  it('are worked out quickly when one credential brings thousands of names of its own', () => {
    const list = (prefix: string) => Array.from({ length: 50 }, (_, i) => `${prefix}.handler-${String(i)}`);
    const s = snap([
      ...Array.from({ length: 400 }, (_, i) => w(`java-${String(i)}`, 'live', { handlers: list('common') })),
      ...Array.from({ length: 100 }, (_, i) => w(`odd:${String(i)}`, 'live', { handlers: list(`odd-${String(i)}`) })),
    ]);
    const start = performance.now();
    const v = workersView(s);
    const took = performance.now() - start;
    expect(v.handlers).toMatchObject({ live: 500, gaps: 5050, lacking: 500, covered: 0 });
    expect(v.handlers.items.find((h) => h.name === 'common.handler-0')).toMatchObject({ status: 'some', have: 400, missing: 100, missingOn: [] });
    expect(rowOf(v, 'java-1').lackCount).toBe(5000);
    // Asking every worker about every name takes over 10 s. The limit leaves room for a busy machine.
    expect(took).toBeLessThan(1000);
  });
});

describe('filters', () => {
  const v = view([w('go-1', 'live', { runningTasks: 4 }), w('GO-2', 'live', { handlers: ['echo'] }), w('x', 'lost')]);

  it('offer All and Live always, the others when they match something or are selected', () => {
    expect(filterOptions(v.counts, 'all').map((f) => [f.id, f.count])).toEqual([
      ['all', 3],
      ['live', 2],
      ['full', 1],
      ['lost', 1],
    ]);
    const nobody = view([w('x', 'lost')]).counts;
    expect(filterOptions(nobody, 'ended').map((f) => [f.id, f.count])).toEqual([
      ['all', 1],
      ['live', 0],
      ['lost', 1],
      ['ended', 0],
    ]);
  });

  it('combine the state, a part of the id in any case, and a missing handler', () => {
    const ids = (query: Partial<Parameters<typeof filterRows>[1]>) => filterRows(v.rows, { filter: 'all', search: '', without: null, ...query }).map((r) => r.workerId);
    expect(ids({})).toHaveLength(3);
    expect(ids({ filter: 'full' })).toEqual(['go-1']);
    expect(ids({ filter: 'lost' })).toEqual(['x']);
    expect(ids({ search: ' go ' })).toEqual(['GO-2', 'go-1']);
    expect(ids({ without: 'sleep' })).toEqual(['GO-2']);
    expect(ids({ without: 'sleep', search: 'x' })).toEqual([]);
  });
});

describe('the screen', () => {
  it('is loading before the first read and failed when that read failed', () => {
    expect(workersScreen({ data: undefined, failed: false })).toEqual({ kind: 'loading' });
    expect(workersScreen({ data: undefined, failed: true })).toEqual({ kind: 'failed' });
  });

  it('is unsupported when the API has no /workers, even after a later failure', () => {
    expect(workersScreen({ data: null, failed: false })).toEqual({ kind: 'unsupported' });
    expect(workersScreen({ data: null, failed: true })).toEqual({ kind: 'unsupported' });
  });

  it('keeps the last data when a read fails', () => {
    expect(workersScreen({ data: snap([]), failed: true })).toMatchObject({ kind: 'empty' });
    expect(workersScreen({ data: snap([w('a', 'lost')], { truncated: true }), failed: true })).toMatchObject({ kind: 'list', view: { truncated: true } });
  });

  it('is old after a failed read, and after three polls without an answer', () => {
    expect(isOld(false, 5000)).toBe(false);
    expect(isOld(true, 0)).toBe(true);
    expect(isOld(false, OLD_AFTER_MS)).toBe(false);
    expect(isOld(false, OLD_AFTER_MS + 1)).toBe(true);
  });
});

describe('what a screen reader hears', () => {
  it('is nothing on an ordinary read', () => {
    expect(announcement(view([w('a', 'live'), w('b', 'lost')]), view([w('a', 'live', { runningTasks: 4 }), w('b', 'lost')]))).toBeNull();
    expect(announcement(view([w('a', 'live')]), view([w('a', 'live'), w('b', 'live')]))).toBeNull();
  });

  it('is a worker that went silent, or several', () => {
    const before = view([w('a', 'live'), w('b', 'live'), w('c', 'live')]);
    expect(announcement(before, view([w('a', 'live'), w('b', 'live'), w('c', 'lost')]))).toBe('c is lost.');
    expect(announcement(before, view([w('a', 'live'), w('b', 'lost'), w('c', 'lost')]))).toBe('2 workers are lost.');
  });

  it('is a worker that came back', () => {
    expect(announcement(view([w('a', 'live'), w('b', 'lost')]), view([w('a', 'live'), w('b', 'live')]))).toBe('b is live again.');
    // Gone from the list after 15 minutes: nobody came back.
    expect(announcement(view([w('a', 'live'), w('b', 'lost')]), view([w('a', 'live')]))).toBeNull();
  });

  it('is never that nothing can run: an idle worker that does not report itself is not in the list', () => {
    expect(announcement(view([w('a', 'lost'), w('old', 'unregistered')]), view([w('a', 'lost')]))).toBeNull();
    expect(announcement(view([w('a', 'live')]), view([w('a', 'lost')]))).toBe('a is lost.');
    expect(announcement(view([w('a', 'live')]), view([w('a', 'ended')]))).toBeNull();
  });
});
