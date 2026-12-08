import { describe, expect, it } from 'vitest';
import { toChaosStatus } from '../../api/chaos';
import { ApiError, NetworkError, retryAfterSeconds } from '../../api/client';
import type { RunDetail, RunTask } from '../../api/types';
import { chaosBlocked, chaosVisible, defaultWorker, describeChaosError, killGone, killTarget, tasksOnWorker } from './rules';

const workers = toChaosStatus({
  enabled: true,
  workers: [
    { workerId: 'worker-3', lastSeen: '2026-12-08T14:00:00Z', busySlots: 0 },
    { workerId: 'worker-1', lastSeen: '2026-12-08T14:00:00Z', busySlots: 1, incarnation: 'inc-a' },
    { workerId: 'worker-2', lastSeen: '2026-12-08T14:00:00Z', busySlots: 1 },
    { lastSeen: 'no id' },
  ],
}).workers;

const t = (key: string, state: RunTask['state'], workerId: string | null): RunTask =>
  ({ id: key, key, handler: 'sleep', state, attempt: 1, maxAttempts: 3, workerId }) as RunTask;

const run = { id: 'r', tasks: [t('a', 'SUCCEEDED', 'worker-3'), t('b', 'RUNNING', 'worker-1'), t('c', 'RUNNING', 'worker-2')] } as RunDetail;

describe('chaos visibility', () => {
  it('shows only when the API says chaos is on', () => {
    expect(chaosVisible({ data: { enabled: true, stallInProgress: false, workers: [] }, isError: false })).toBe(true);
    expect(chaosVisible({ data: { enabled: false, stallInProgress: false, workers: [] }, isError: false })).toBe(false);
    // A stall in progress keeps the strip on screen; only the buttons pause.
    expect(chaosVisible({ data: { enabled: true, stallInProgress: true, workers: [] }, isError: false })).toBe(true);
    expect(chaosVisible({ data: undefined, isError: false })).toBe(false);
    expect(chaosVisible({ data: undefined, isError: true })).toBe(false);
  });

  it('reads the status defensively and lists workers by id', () => {
    expect(toChaosStatus({})).toEqual({ enabled: false, stallInProgress: false, workers: [] });
    expect(toChaosStatus({ enabled: true, stallInProgress: true }).stallInProgress).toBe(true);
    expect(workers[0]?.incarnation).toBe('inc-a');
    expect(workers[1]?.incarnation).toBeNull();
    expect(toChaosStatus({ enabled: 'yes' }).enabled).toBe(false);
    expect(workers.map((w) => w.workerId)).toEqual(['worker-1', 'worker-2', 'worker-3']);
  });
});

describe('default worker', () => {
  it('starts on the worker running the selected task', () => {
    expect(defaultWorker(workers, run, 'c')).toBe('worker-2');
  });

  it('otherwise any worker running a task of this run, then the first listed', () => {
    expect(defaultWorker(workers, run, 'a')).toBe('worker-1');
    expect(defaultWorker(workers, { ...run, tasks: [] }, null)).toBe('worker-1');
    expect(defaultWorker([], run, 'b')).toBeNull();
  });

  it('ignores a worker the API no longer lists', () => {
    const gone: RunDetail = { ...run, tasks: [t('b', 'RUNNING', 'worker-9')] };
    expect(defaultWorker(workers, gone, 'b')).toBe('worker-1');
  });

  it('names the tasks of this run on a worker', () => {
    expect(tasksOnWorker(run, 'worker-1')).toEqual(['b']);
    expect(tasksOnWorker(run, 'worker-3')).toEqual([]);
    expect(tasksOnWorker(run, null)).toEqual([]);
  });
});

describe('kill target and stalls', () => {
  it('freezes the incarnation the operator saw', () => {
    expect(killTarget(workers, 'worker-1')).toEqual({ workerId: 'worker-1', incarnation: 'inc-a' });
    expect(killTarget(workers, 'worker-9')).toEqual({ workerId: 'worker-9', incarnation: null });
  });

  it('tells a restart from a worker that is gone or chaos that is off', () => {
    const target = { workerId: 'worker-1', incarnation: 'inc-a' };
    const status = (incarnation: string | null, enabled = true) => ({
      enabled,
      stallInProgress: false,
      workers: incarnation ? [{ workerId: 'worker-1', lastSeen: null, busySlots: 0, incarnation }] : [],
    });
    expect(killGone(target, status('inc-b'))).toBe('restarted');
    expect(killGone(target, status(null))).toBe('gone');
    expect(killGone(target, status('inc-a'))).toBe('gone');
    expect(killGone(target, status('inc-b', false))).toBe('off');
    expect(killGone(target, undefined)).toBe('off');
  });

  it('pauses both actions during a stall and on a finished run', () => {
    expect(chaosBlocked({ enabled: true, stallInProgress: true, workers: [] }, false)).toMatch(/database is stalled/);
    expect(chaosBlocked({ enabled: true, stallInProgress: false, workers: [] }, true)).toMatch(/run has finished/);
    expect(chaosBlocked({ enabled: true, stallInProgress: false, workers: [] }, false)).toBeNull();
  });
});

describe('chaos errors', () => {
  it('treats 404 as switched off', () => {
    expect(describeChaosError(new ApiError(404, null, ''))).toEqual({ message: 'Chaos is switched off on this API, so nothing was done.', disabled: true });
  });

  it('says the worker restarted when its incarnation changed', () => {
    expect(describeChaosError(new ApiError(404, null, ''), { chaosStillOn: true, worker: 'worker-1', restarted: true }).message).toBe(
      'worker-1 restarted since you picked it (a new incarnation), so nothing was killed. Kill it again to stop the new one.',
    );
  });

  it('tells a worker that is gone from chaos that is off', () => {
    expect(describeChaosError(new ApiError(404, null, ''), { chaosStillOn: true, worker: 'worker-1' })).toEqual({
      message: 'worker-1 is no longer live, so there was nothing to kill. Pick another worker.',
      disabled: false,
    });
    expect(describeChaosError(new ApiError(409, null, '')).message).toBe('A database stall is still in progress. Try again once it ends.');
  });

  it('says how long to wait on 429', () => {
    expect(describeChaosError(new ApiError(429, null, '', 7)).message).toBe('Too many chaos actions in a row. Try again in 7 s.');
    expect(describeChaosError(new ApiError(429, null, '')).message).toMatch(/Wait a moment/);
  });

  it('explains a 401 and passes anything else through', () => {
    expect(describeChaosError(new ApiError(401, null, '')).message).toMatch(/Sign in again/);
    expect(describeChaosError(new NetworkError(new Error('x'))).message).toMatch(/Couldn't reach the API/);
  });

  it('reads Retry-After as seconds or as a date', () => {
    expect(retryAfterSeconds('12')).toBe(12);
    expect(retryAfterSeconds(new Date(10_000).toUTCString(), 0)).toBe(10);
    expect(retryAfterSeconds('soon')).toBeNull();
    expect(retryAfterSeconds(null)).toBeNull();
  });
});
