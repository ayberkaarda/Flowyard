import { QueryClient, QueryObserver } from '@tanstack/react-query';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { fetchRun, keys } from '../api/queries';
import { toRunDetail } from '../api/normalize';
import type { RunDetail } from '../api/types';
import { eventsUrl, openEventStream, type StreamStatus } from './connection';
import { createDispatcher } from './dispatch';

type Listener = (event: MessageEvent<string>) => void;

class FakeSource {
  static all: FakeSource[] = [];
  readyState = 0;
  closed = false;
  private listeners = new Map<string, Listener[]>();
  constructor(readonly url: string) {
    FakeSource.all.push(this);
  }
  addEventListener(name: string, fn: Listener) {
    this.listeners.set(name, [...(this.listeners.get(name) ?? []), fn]);
  }
  close() {
    this.closed = true;
    this.readyState = 2;
  }
  emit(name: string, data?: unknown) {
    for (const fn of this.listeners.get(name) ?? []) fn(new MessageEvent(name, { data: data === undefined ? '' : JSON.stringify(data) }));
  }
  open() {
    this.readyState = 1;
    this.emit('open');
  }
  fail(closed: boolean) {
    this.readyState = closed ? 2 : 0;
    this.emit('error');
  }
}

const create = (url: string) => new FakeSource(url) as unknown as EventSource;

describe('openEventStream', () => {
  beforeEach(() => {
    FakeSource.all = [];
    vi.useFakeTimers();
  });
  afterEach(() => {
    vi.useRealTimers();
  });

  it('filters by run when asked', () => {
    expect(eventsUrl(null)).toBe('/api/events');
    expect(eventsUrl('a b')).toBe('/api/events?runId=a%20b');
  });

  it('resyncs on every open and reconnects with backoff after the source closes', () => {
    const statuses: StreamStatus['kind'][] = [];
    const onOpen = vi.fn();
    const stop = openEventStream({ url: '/api/events', onEvent: vi.fn(), onOpen, onStatus: (s) => statuses.push(s.kind), createSource: create, backoffMs: [1000, 2000] });

    FakeSource.all[0]?.open();
    expect(onOpen).toHaveBeenCalledTimes(1);

    // The browser is retrying by itself: no new source yet.
    FakeSource.all[0]?.fail(false);
    expect(FakeSource.all).toHaveLength(1);

    // It gave up: a fresh source after the first backoff step, and a resync once it opens.
    FakeSource.all[0]?.fail(true);
    vi.advanceTimersByTime(999);
    expect(FakeSource.all).toHaveLength(1);
    vi.advanceTimersByTime(1);
    expect(FakeSource.all).toHaveLength(2);
    FakeSource.all[1]?.open();
    expect(onOpen).toHaveBeenCalledTimes(2);
    expect(statuses).toEqual(['connecting', 'live', 'reconnecting', 'reconnecting', 'live']);

    stop();
    expect(FakeSource.all[1]?.closed).toBe(true);
  });

  it('parses named events and drops malformed ones', () => {
    const onEvent = vi.fn();
    openEventStream({ url: '/api/events', onEvent, onOpen: vi.fn(), onStatus: vi.fn(), createSource: create });
    const source = FakeSource.all[0];
    source?.emit('task.state_changed', { runId: 'r', taskId: 't', taskKey: 'k', state: 'RUNNING', previousState: 'READY', attempt: 1, ts: '2026-12-08T14:00:00.000Z' });
    source?.emit('task.state_changed', { runId: 'r', state: 'BOGUS' });
    expect(onEvent).toHaveBeenCalledTimes(1);
    expect(onEvent.mock.calls[0]?.[0]).toMatchObject({ type: 'task.state_changed', state: 'RUNNING' });
  });
});

describe('dispatcher', () => {
  it('folds events into cached runs and asks for a refetch on reconnect', () => {
    const client = new QueryClient();
    const run: RunDetail = toRunDetail({
      id: 'r',
      workflow: { id: 'w', name: 'wf', version: 1 },
      state: 'RUNNING',
      createdAt: '2026-12-08T14:00:00.000Z',
      tasks: [{ id: 't', key: 'k', handler: 'echo', state: 'READY', attempt: 0, maxAttempts: 3, updatedAt: '2026-12-08T14:00:00.000Z' }],
      edges: [],
    });
    client.setQueryData(keys.run('r'), run);
    const { dispatch, resync, dispose } = createDispatcher(client);

    dispatch({ type: 'task.state_changed', runId: 'r', taskId: 't', taskKey: 'k', state: 'RUNNING', previousState: 'READY', attempt: 1, workerId: 'w1', leaseUntil: '2026-12-08T14:00:31.000Z', availableAt: null, error: null, ts: '2026-12-08T14:00:01.000Z' });
    expect(client.getQueryData<RunDetail>(keys.run('r'))?.tasks[0]).toMatchObject({ state: 'RUNNING', workerId: 'w1' });

    dispatch({ type: 'task.log', runId: 'r', taskId: 't', taskKey: 'k', id: 1, attempt: 1, ts: '2026-12-08T14:00:01.000Z', level: 'INFO', message: 'hi' });
    // No log cache yet: the first fetch reads it, nothing is invented.
    expect(client.getQueryData(keys.taskLogs('t'))).toBeUndefined();

    resync('r');
    expect(client.getQueryState(keys.run('r'))?.isInvalidated).toBe(true);
    dispose();
  });
});

describe('stream.resync', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('refetches the run from REST and merges the snapshot into the cache', async () => {
    FakeSource.all = [];
    const task = (state: string, attempt: number, updatedAt: string) => ({ id: 't', key: 'k', handler: 'echo', state, attempt, maxAttempts: 3, updatedAt });
    const snapshot = (tasks: unknown[]) => ({ id: 'r', workflow: { id: 'w', name: 'wf', version: 1 }, state: 'RUNNING', createdAt: '2026-12-08T14:00:00.000Z', tasks, edges: [] });
    let body = snapshot([task('RUNNING', 1, '2026-12-08T14:00:01.000Z')]);
    const fetchMock = vi.fn<(input: RequestInfo | URL) => Promise<Response>>(() => Promise.resolve(new Response(JSON.stringify(body), { status: 200, headers: { 'Content-Type': 'application/json' } })));
    vi.stubGlobal('fetch', fetchMock);

    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    const observer = new QueryObserver(client, { queryKey: keys.run('r'), queryFn: ({ signal }) => fetchRun(client, 'r', signal) });
    const unsubscribe = observer.subscribe(() => undefined);
    await vi.waitFor(() => {
      expect(client.getQueryData<RunDetail>(keys.run('r'))?.tasks[0]?.state).toBe('RUNNING');
    });

    const { dispatch, resync, dispose } = createDispatcher(client);
    const stop = openEventStream({ url: eventsUrl('r'), onEvent: dispatch, onOpen: () => { resync('r'); }, onStatus: vi.fn(), createSource: create });
    const source = FakeSource.all[0];
    source?.open();
    await vi.waitFor(() => {
      expect(client.isFetching()).toBe(0);
    });
    const callsBefore = fetchMock.mock.calls.length;

    // While the server's listener was down the task finished; only the resync can tell us.
    body = snapshot([task('SUCCEEDED', 1, '2026-12-08T14:00:02.000Z')]);
    source?.emit('stream.resync', { ts: '2026-12-08T14:00:03.000Z' });

    await vi.waitFor(() => {
      expect(client.getQueryData<RunDetail>(keys.run('r'))?.tasks[0]?.state).toBe('SUCCEEDED');
    });
    expect(fetchMock.mock.calls.length).toBe(callsBefore + 1);
    expect(fetchMock.mock.calls.at(-1)?.[0]).toBe('/api/runs/r');
    expect(client.getQueryData<RunDetail>(keys.run('r'))?.taskCounts).toEqual({ SUCCEEDED: 1 });

    stop();
    dispose();
    unsubscribe();
  });
});
