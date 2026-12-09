import { QueryClient, QueryObserver } from '@tanstack/react-query';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { fetchRun, keys } from '../api/queries';
import { fetchEventTicket } from '../api/tickets';
import { clearToken, storeToken } from '../auth/token';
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

  it('puts the single-use ticket in the URL and filters by run when asked', () => {
    expect(eventsUrl('t1', null)).toBe('/api/events?ticket=t1');
    expect(eventsUrl('t-2_x', 'a b')).toBe('/api/events?ticket=t-2_x&runId=a+b');
  });

  it('fetches a fresh ticket before the first connect and before every reconnect', async () => {
    const statuses: StreamStatus['kind'][] = [];
    const onOpen = vi.fn();
    let issued = 0;
    const resolveUrl = vi.fn(() => Promise.resolve(eventsUrl(`t${++issued}`, 'r')));
    const stop = openEventStream({ resolveUrl, onEvent: vi.fn(), onOpen, onStatus: (s) => statuses.push(s.kind), createSource: create, backoffMs: [1000, 2000], quickRetryMs: 250 });

    // The ticket comes first; only then is a source opened, with that ticket.
    expect(resolveUrl).toHaveBeenCalledTimes(1);
    expect(FakeSource.all).toHaveLength(0);
    await vi.advanceTimersByTimeAsync(0);
    expect(FakeSource.all.map((s) => s.url)).toEqual(['/api/events?ticket=t1&runId=r']);
    FakeSource.all[0]?.open();
    expect(onOpen).toHaveBeenCalledTimes(1);

    // The live stream drops: the spent source is closed (the browser would replay its used
    // ticket) and a quiet retry asks for a new ticket.
    FakeSource.all[0]?.fail(false);
    expect(FakeSource.all[0]?.closed).toBe(true);
    await vi.advanceTimersByTimeAsync(249);
    expect(resolveUrl).toHaveBeenCalledTimes(1);
    await vi.advanceTimersByTimeAsync(1);
    expect(resolveUrl).toHaveBeenCalledTimes(2);
    expect(FakeSource.all.map((s) => s.url)).toEqual(['/api/events?ticket=t1&runId=r', '/api/events?ticket=t2&runId=r']);

    // That one fails before opening: now the stepped backoff applies, again with a new ticket.
    FakeSource.all[1]?.fail(true);
    await vi.advanceTimersByTimeAsync(999);
    expect(resolveUrl).toHaveBeenCalledTimes(2);
    await vi.advanceTimersByTimeAsync(1);
    expect(resolveUrl).toHaveBeenCalledTimes(3);
    expect(FakeSource.all[2]?.url).toBe('/api/events?ticket=t3&runId=r');
    FakeSource.all[2]?.open();
    expect(onOpen).toHaveBeenCalledTimes(2);
    expect(statuses).toEqual(['connecting', 'live', 'reconnecting', 'reconnecting', 'live']);

    stop();
    expect(FakeSource.all[2]?.closed).toBe(true);
  });

  it('retries with backoff when a ticket cannot be had, without opening a source', async () => {
    const statuses: StreamStatus[] = [];
    const resolveUrl = vi
      .fn<() => Promise<string>>()
      .mockRejectedValueOnce(new Error('down'))
      .mockResolvedValue(eventsUrl('fresh', null));
    const stop = openEventStream({ resolveUrl, onEvent: vi.fn(), onOpen: vi.fn(), onStatus: (s) => statuses.push(s), createSource: create, backoffMs: [1000] });
    await vi.advanceTimersByTimeAsync(0);
    expect(FakeSource.all).toHaveLength(0);
    expect(statuses.at(-1)).toMatchObject({ kind: 'reconnecting' });
    expect((statuses.at(-1) as { retryAt: number | null }).retryAt).not.toBeNull();
    await vi.advanceTimersByTimeAsync(1000);
    expect(FakeSource.all.map((s) => s.url)).toEqual(['/api/events?ticket=fresh']);
    stop();
  });

  it('trades the stored token for a ticket over POST, and only the ticket reaches the URL', async () => {
    const token = 'operator-token-0123456789abcdef';
    storeToken(token);
    const calls: { url: string; method: string; auth: string | null }[] = [];
    let n = 0;
    vi.stubGlobal(
      'fetch',
      vi.fn((input: RequestInfo | URL, init?: RequestInit) => {
        calls.push({ url: typeof input === 'string' ? input : input instanceof URL ? input.href : input.url, method: init?.method ?? 'GET', auth: new Headers(init?.headers).get('Authorization') });
        return Promise.resolve(new Response(JSON.stringify({ ticket: `tk${++n}`, expiresAt: '2026-12-08T14:00:30Z' }), { status: 201, headers: { 'Content-Type': 'application/json' } }));
      }),
    );
    const stop = openEventStream({
      resolveUrl: async () => eventsUrl((await fetchEventTicket()).ticket, null),
      onEvent: vi.fn(),
      onOpen: vi.fn(),
      onStatus: vi.fn(),
      createSource: create,
      quickRetryMs: 100,
    });
    await vi.advanceTimersByTimeAsync(0);
    FakeSource.all[0]?.open();
    FakeSource.all[0]?.fail(true);
    await vi.advanceTimersByTimeAsync(100);

    expect(calls).toEqual([
      { url: '/api/events/tickets', method: 'POST', auth: `Bearer ${token}` },
      { url: '/api/events/tickets', method: 'POST', auth: `Bearer ${token}` },
    ]);
    expect(FakeSource.all.map((s) => s.url)).toEqual(['/api/events?ticket=tk1', '/api/events?ticket=tk2']);
    for (const source of FakeSource.all) expect(source.url).not.toContain(token);
    stop();
    clearToken();
    vi.unstubAllGlobals();
  });

  it('keeps no replica affinity: a ticket from any replica opens the stream, and a 503 for a ticket is retried', async () => {
    storeToken('operator-token-0123456789abcdef');
    // Behind the proxy every request may land on another replica. The first one cannot reach the
    // database (503 with a problem body); the next answer comes from the other replica.
    const answers = [
      new Response(JSON.stringify({ title: 'Service Unavailable', status: 503, detail: 'The database cannot be reached.' }), {
        status: 503,
        headers: { 'Content-Type': 'application/problem+json', 'X-Flowyard-Instance': 'replica-a' },
      }),
      new Response(JSON.stringify({ ticket: 'from-b', expiresAt: '2026-12-08T14:00:30Z' }), { status: 201, headers: { 'Content-Type': 'application/json', 'X-Flowyard-Instance': 'replica-b' } }),
      new Response(JSON.stringify({ ticket: 'from-a', expiresAt: '2026-12-08T14:00:31Z' }), { status: 201, headers: { 'Content-Type': 'application/json', 'X-Flowyard-Instance': 'replica-a' } }),
    ];
    vi.stubGlobal('fetch', vi.fn(() => Promise.resolve(answers.shift() ?? new Response(null, { status: 500 }))));
    const onEvent = vi.fn();
    const stop = openEventStream({
      resolveUrl: async () => eventsUrl((await fetchEventTicket()).ticket, null),
      onEvent,
      onOpen: vi.fn(),
      onStatus: vi.fn(),
      createSource: create,
      backoffMs: [1000],
      quickRetryMs: 250,
    });
    await vi.advanceTimersByTimeAsync(0);
    expect(FakeSource.all).toHaveLength(0);
    await vi.advanceTimersByTimeAsync(1000);
    expect(FakeSource.all.map((s) => s.url)).toEqual(['/api/events?ticket=from-b']);
    FakeSource.all[0]?.open();
    // The replica holding the stream dies; the reconnect takes a ticket from the survivor.
    FakeSource.all[0]?.fail(true);
    await vi.advanceTimersByTimeAsync(250);
    expect(FakeSource.all.map((s) => s.url)).toEqual(['/api/events?ticket=from-b', '/api/events?ticket=from-a']);
    FakeSource.all[1]?.open();
    FakeSource.all[1]?.emit('leader.changed', { epoch: 8, instanceId: 'replica-a', ts: '2026-12-08T14:00:02.000Z' });
    expect(onEvent).toHaveBeenCalledWith({ type: 'leader.changed', epoch: 8, instanceId: 'replica-a', ts: '2026-12-08T14:00:02.000Z' });
    stop();
    clearToken();
    vi.unstubAllGlobals();
  });

  it('parses named events and drops malformed ones', async () => {
    const onEvent = vi.fn();
    openEventStream({ resolveUrl: () => Promise.resolve('/api/events?ticket=t'), onEvent, onOpen: vi.fn(), onStatus: vi.fn(), createSource: create });
    await vi.advanceTimersByTimeAsync(0);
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
    const stop = openEventStream({ resolveUrl: () => Promise.resolve(eventsUrl('t', 'r')), onEvent: dispatch, onOpen: () => { resync('r'); }, onStatus: vi.fn(), createSource: create });
    await vi.waitFor(() => {
      expect(FakeSource.all).toHaveLength(1);
    });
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
