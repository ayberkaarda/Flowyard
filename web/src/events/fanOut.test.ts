import { QueryClient } from '@tanstack/react-query';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { keys } from '../api/queries';
import type { Page, RunDetail, RunSummary } from '../api/types';
import { afterExpansion, at, beforeExpansion, graphExtended, RUN_ID } from '../test/fanOutRun';
import { createDispatcher } from './dispatch';
import { parseEvent, type TaskStateChanged } from './eventTypes';
import { applyGraphExtended, applyGraphExtendedToList, applyTaskStateChanged, mergeRunSnapshot } from './merge';

const changed = (index: number, state: TaskStateChanged['state'], seconds: number): TaskStateChanged => ({
  type: 'task.state_changed',
  runId: RUN_ID,
  taskId: `b${String(index)}`,
  taskKey: `resize[${String(index)}]`,
  state,
  previousState: state === 'RUNNING' ? 'READY' : 'RUNNING',
  attempt: 1,
  workerId: 'worker-1',
  leaseUntil: null,
  availableAt: null,
  error: null,
  ts: at(seconds),
});

describe('parseEvent run.graph_extended', () => {
  it('reads the contract payload, tasks in index order', () => {
    const data = JSON.stringify({
      runId: RUN_ID,
      fanOut: 'resize',
      source: 'list',
      joins: ['collect'],
      count: 2,
      handler: 'sleep',
      maxAttempts: 3,
      tasks: [
        { id: 'b2', key: 'resize[1]', index: 1, idempotencyKey: 'k1' },
        { id: 'b1', key: 'resize[0]', index: 0, idempotencyKey: 'k0' },
      ],
      ts: '2026-12-09T10:15:30.123Z',
    });
    const event = parseEvent('run.graph_extended', data);
    expect(event).toMatchObject({ type: 'run.graph_extended', fanOut: 'resize', source: 'list', count: 2, maxAttempts: 3, joins: ['collect'] });
    expect(event?.type === 'run.graph_extended' && event.tasks.map((t) => t.key)).toEqual(['resize[0]', 'resize[1]']);
  });

  it('accepts an empty fan-out and rejects malformed ones', () => {
    const empty = parseEvent('run.graph_extended', JSON.stringify({ runId: 'r', fanOut: 'f', source: 's', joins: [], count: 0, tasks: [], ts: 'x' }));
    expect(empty).toMatchObject({ count: 0, tasks: [] });
    expect(parseEvent('run.graph_extended', JSON.stringify({ runId: 'r', fanOut: 'f', source: 's', tasks: [{ id: 'x' }] }))).toBeNull();
    expect(parseEvent('run.graph_extended', JSON.stringify({ runId: 'r', source: 's', tasks: [] }))).toBeNull();
  });
});

describe('applyGraphExtended', () => {
  it('adds the children READY at attempt 0 before the join, with their edges, and marks the fan-out expanded', () => {
    const run = applyGraphExtended(beforeExpansion('SUCCEEDED'), graphExtended(3));
    expect(run.tasks.map((t) => t.key)).toEqual(['list', 'resize[0]', 'resize[1]', 'resize[2]', 'collect', 'publish']);
    const child = run.tasks[2];
    expect(child).toMatchObject({ state: 'READY', attempt: 0, maxAttempts: 3, handler: 'sleep', fanOut: { key: 'resize', index: 1 }, updatedAt: at(2) });
    expect(run.edges.filter((e) => e.fanOut === null).map((e) => `${e.parent}>${e.child}`)).toEqual([
      'collect>publish',
      'list>resize[0]',
      'resize[0]>collect',
      'list>resize[1]',
      'resize[1]>collect',
      'list>resize[2]',
      'resize[2]>collect',
    ]);
    expect(run.edges.some((e) => e.fanOut === 'resize')).toBe(true);
    expect(run.fanOuts[0]).toMatchObject({ expanded: true, count: 3 });
    expect(run.taskCounts).toEqual({ SUCCEEDED: 1, READY: 3, PENDING: 2 });
  });

  it('is a no-op the second time, and after a snapshot that already holds the children', () => {
    const once = applyGraphExtended(beforeExpansion('SUCCEEDED'), graphExtended(3));
    expect(applyGraphExtended(once, graphExtended(3))).toBe(once);
    const snapshot = afterExpansion(3);
    expect(applyGraphExtended(snapshot, graphExtended(3))).toBe(snapshot);
  });

  it('never resets a child that already moved on', () => {
    const running = applyTaskStateChanged(applyGraphExtended(beforeExpansion('SUCCEEDED'), graphExtended(2)), changed(0, 'RUNNING', 3));
    const again = applyGraphExtended(running, graphExtended(2));
    expect(again.tasks.find((t) => t.key === 'resize[0]')?.state).toBe('RUNNING');
  });

  it('expands with no items: no task, the fan-out marked with count 0', () => {
    const run = applyGraphExtended(beforeExpansion('SUCCEEDED'), graphExtended(0));
    expect(run.tasks).toHaveLength(3);
    expect(run.fanOuts[0]).toMatchObject({ expanded: true, count: 0 });
  });

  it('ignores another run', () => {
    const run = beforeExpansion();
    expect(applyGraphExtended(run, { ...graphExtended(2), runId: 'other' })).toBe(run);
  });
});

describe('snapshot merge with an expansion, both arrival orders', () => {
  it('event first, then an older snapshot read before the expansion: the children stay', () => {
    const live = applyTaskStateChanged(applyGraphExtended(beforeExpansion('SUCCEEDED'), graphExtended(2)), changed(1, 'RUNNING', 3));
    const merged = mergeRunSnapshot(live, beforeExpansion('SUCCEEDED'));
    expect(merged.tasks.map((t) => t.key)).toEqual(['list', 'resize[0]', 'resize[1]', 'collect', 'publish']);
    expect(merged.tasks.find((t) => t.key === 'resize[1]')?.state).toBe('RUNNING');
    expect(merged.fanOuts[0]).toMatchObject({ expanded: true, count: 2 });
    expect(merged.edges.filter((e) => e.child === 'collect')).toHaveLength(3);
  });

  it('snapshot first, then the event: nothing changes', () => {
    const snapshot = mergeRunSnapshot(beforeExpansion(), afterExpansion(2));
    expect(applyGraphExtended(snapshot, graphExtended(2))).toBe(snapshot);
  });

  it('a newer snapshot wins over the event-made children', () => {
    const live = applyGraphExtended(beforeExpansion('SUCCEEDED'), graphExtended(2));
    const merged = mergeRunSnapshot(live, afterExpansion(2, 'SUCCEEDED'));
    expect(merged.tasks.filter((t) => t.fanOut).map((t) => t.state)).toEqual(['SUCCEEDED', 'SUCCEEDED']);
    expect(merged.tasks).toHaveLength(5);
  });
});

describe('runs list', () => {
  const listed = (taskCounts: Record<string, number>): Page<RunSummary> => ({
    items: [{ id: RUN_ID, workflowName: 'thumbnails', workflowVersion: 1, state: 'RUNNING', createdAt: at(0), finishedAt: null, taskCounts }],
    page: 0,
    size: 50,
    total: 1,
  });

  it('never adds the children itself: a list read after the commit already counts them', () => {
    const afterCommit = listed({ SUCCEEDED: 1, READY: 4, PENDING: 2 });
    const result = applyGraphExtendedToList(afterCommit, graphExtended(4));
    expect(result.page).toBe(afterCommit);
    expect(result.refetch).toBe(true);
    expect(applyGraphExtendedToList(afterCommit, { ...graphExtended(4), runId: 'x' })).toEqual({ page: afterCommit, refetch: false });
  });

  it('a list read after the commit keeps its counts and is read again once', () => {
    vi.useFakeTimers();
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    const key = keys.runs(null, 0);
    client.setQueryData(key, listed({ SUCCEEDED: 1, READY: 4, PENDING: 2 }));
    const invalidate = vi.spyOn(client, 'invalidateQueries');
    const dispatcher = createDispatcher(client);
    dispatcher.dispatch(graphExtended(4));
    dispatcher.dispatch(graphExtended(4));
    expect(client.getQueryData<Page<RunSummary>>(key)?.items[0]?.taskCounts).toEqual({ SUCCEEDED: 1, READY: 4, PENDING: 2 });
    vi.advanceTimersByTime(300);
    expect(invalidate.mock.calls.filter(([f]) => JSON.stringify(f?.queryKey) === JSON.stringify(keys.runsAll))).toHaveLength(1);
    dispatcher.dispose();
    vi.useRealTimers();
  });
});

describe('dispatcher', () => {
  afterEach(() => {
    vi.useRealTimers();
  });

  const setup = (run: RunDetail) => {
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    client.setQueryData(keys.run(RUN_ID), run);
    const dispatcher = createDispatcher(client);
    const read = () => client.getQueryData<RunDetail>(keys.run(RUN_ID));
    return { client, dispatcher, read };
  };

  it('keeps a child event that arrives before its expansion and applies it once the children exist', () => {
    vi.useFakeTimers();
    const { dispatcher, read } = setup(beforeExpansion('SUCCEEDED'));
    dispatcher.dispatch(changed(1, 'RUNNING', 3));
    expect(read()?.tasks.some((t) => t.key === 'resize[1]')).toBe(false);
    dispatcher.dispatch(graphExtended(2));
    expect(read()?.tasks.find((t) => t.key === 'resize[1]')?.state).toBe('RUNNING');
    expect(read()?.tasks.find((t) => t.key === 'resize[0]')?.state).toBe('READY');
    dispatcher.dispose();
  });

  it('refetches the run once when an event names a task it does not hold', () => {
    vi.useFakeTimers();
    const { client, dispatcher } = setup(beforeExpansion('SUCCEEDED'));
    const invalidate = vi.spyOn(client, 'invalidateQueries');
    dispatcher.dispatch(changed(0, 'RUNNING', 3));
    dispatcher.dispatch(changed(1, 'RUNNING', 3));
    vi.advanceTimersByTime(400);
    const runCalls = invalidate.mock.calls.filter(([filters]) => JSON.stringify(filters?.queryKey) === JSON.stringify(keys.run(RUN_ID)));
    expect(runCalls).toHaveLength(1);
    dispatcher.dispose();
  });

  it('applies the same expansion twice as once', () => {
    const { dispatcher, read } = setup(beforeExpansion('SUCCEEDED'));
    dispatcher.dispatch(graphExtended(3));
    const first = read();
    dispatcher.dispatch(graphExtended(3));
    expect(read()).toBe(first);
    dispatcher.dispose();
  });

  it('folds updates of a large run in once per frame', () => {
    vi.useFakeTimers();
    vi.stubGlobal('requestAnimationFrame', (fn: () => void) => setTimeout(fn, 16));
    const { dispatcher, read } = setup(applyGraphExtended(beforeExpansion('SUCCEEDED'), graphExtended(250)));
    const before = read();
    dispatcher.dispatch(changed(0, 'RUNNING', 3));
    dispatcher.dispatch(changed(1, 'RUNNING', 3));
    expect(read()).toBe(before);
    vi.advanceTimersByTime(20);
    expect(read()?.tasks.filter((t) => t.state === 'RUNNING')).toHaveLength(2);
    dispatcher.dispose();
    vi.unstubAllGlobals();
  });
});
