import { afterEach, describe, expect, it, vi } from 'vitest';
import { fetchWorkers, toWorkersSnapshot } from './workers';

const row = {
  workerId: 'compose:go-1',
  connection: 'worker-api',
  kind: 'go',
  version: '0.12.0',
  credential: 'compose',
  state: 'live',
  duplicateId: false,
  concurrency: 8,
  runningTasks: 3,
  handlers: ['echo', 7, ''],
  startedAt: '2026-12-14T10:00:00Z',
  lastSeenAt: '2026-12-14T10:01:00Z',
  lastSeenAgoMillis: 4200,
  expiresAfterMillis: 30000,
  endedAt: null,
};

describe('the /workers answer', () => {
  it('is normalised field by field', () => {
    const s = toWorkersSnapshot({ sampledAt: '2026-12-14T10:01:04Z', truncated: true, workers: [row] }, 99);
    expect(s).toMatchObject({ sampledAt: '2026-12-14T10:01:04Z', truncated: true, receivedAt: 99 });
    expect(s.workers[0]).toEqual({
      workerId: 'compose:go-1',
      connection: 'worker-api',
      kind: 'go',
      version: '0.12.0',
      credential: 'compose',
      state: 'live',
      duplicateId: false,
      concurrency: 8,
      runningTasks: 3,
      handlers: ['echo'],
      handlerCount: 1,
      startedAt: '2026-12-14T10:00:00Z',
      lastSeenAt: '2026-12-14T10:01:00Z',
      lastSeenAgoMillis: 4200,
      expiresAfterMillis: 30000,
      endedAt: null,
    });
  });

  it('copes with junk: drops rows without an id, never shows an unknown state as live, derives the connection', () => {
    const s = toWorkersSnapshot(
      { workers: [{ workerId: 'worker-1', state: 'weird', runningTasks: -1, concurrency: 0, lastSeenAgoMillis: 'x' }, { state: 'live' }, null, 'x'] },
      1,
    );
    expect(s.truncated).toBe(false);
    expect(s.workers).toHaveLength(1);
    expect(s.workers[0]).toMatchObject({ state: 'lost', connection: 'database', runningTasks: null, concurrency: null, lastSeenAgoMillis: null, handlers: [] });
    expect(toWorkersSnapshot(undefined, 1)).toEqual({ sampledAt: null, truncated: false, workers: [], receivedAt: 1 });
  });

  it('reads how many handlers there are beyond the ones it lists', () => {
    const counts = (over: Record<string, unknown>) => toWorkersSnapshot({ workers: [{ ...row, handlers: ['a', 'b'], ...over }] }, 1).workers[0]?.handlerCount;
    expect(counts({ handlerCount: 62 })).toBe(62);
    // An older API sends no count, an unregistered worker null.
    expect(counts({})).toBe(2);
    expect(counts({ handlers: null, handlerCount: null })).toBe(0);
    expect(counts({ handlerCount: 1 })).toBe(2);
  });

  it('keeps an unregistered worker with null registry fields, and both rows of a duplicate id', () => {
    const s = toWorkersSnapshot(
      {
        workers: [
          { workerId: 'w-old', state: 'unregistered', runningTasks: 2 },
          { ...row, workerId: 'w-1', connection: 'database', duplicateId: true },
          { ...row, workerId: 'w-1', connection: 'database', duplicateId: true },
        ],
      },
      1,
    );
    expect(s.workers).toHaveLength(3);
    expect(s.workers[0]).toMatchObject({ state: 'unregistered', kind: null, version: null, concurrency: null, runningTasks: 2 });
  });
});

describe('fetchWorkers', () => {
  afterEach(() => vi.unstubAllGlobals());

  const answer = (status: number, body: unknown) =>
    vi.stubGlobal('fetch', vi.fn(() => Promise.resolve(new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json' } }))));

  it('stamps the time of the read', async () => {
    answer(200, { workers: [row] });
    const before = Date.now();
    const s = await fetchWorkers();
    expect(s?.workers).toHaveLength(1);
    expect(s?.receivedAt).toBeGreaterThanOrEqual(before);
  });

  it('answers null on 404 and throws on other errors', async () => {
    answer(404, { error: 'not found' });
    expect(await fetchWorkers()).toBeNull();
    answer(503, { error: 'busy' });
    await expect(fetchWorkers()).rejects.toThrow();
  });
});
