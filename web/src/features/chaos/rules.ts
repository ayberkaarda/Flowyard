import { ApiError } from '../../api/client';
import type { ChaosStatus, ChaosWorker, KillTarget } from '../../api/chaos';
import { describeError } from '../../api/errors';
import type { RunDetail } from '../../api/types';

/**
 * Chaos shows only when the API says it is on. A 404 (switched off), a refused token or an API that
 * can't be reached all hide it: a broken chaos button is worse than none.
 */
export function chaosVisible(query: { data?: ChaosStatus; isError: boolean }): boolean {
  return !query.isError && query.data?.enabled === true;
}

/**
 * The worker the menu starts on: the one running the selected task, then any worker running a task of
 * this run, then the first one listed.
 */
export function defaultWorker(workers: readonly ChaosWorker[], run: RunDetail, selectedKey: string | null): string | null {
  const known = new Set(workers.map((w) => w.workerId));
  const selected = selectedKey ? run.tasks.find((t) => t.key === selectedKey) : undefined;
  if (selected?.state === 'RUNNING' && selected.workerId && known.has(selected.workerId)) return selected.workerId;
  const busy = run.tasks.find((t) => t.state === 'RUNNING' && t.workerId && known.has(t.workerId));
  if (busy?.workerId) return busy.workerId;
  return workers[0]?.workerId ?? null;
}

/** The worker and the incarnation to kill, frozen when the confirmation opens. */
export function killTarget(workers: readonly ChaosWorker[], workerId: string): KillTarget {
  return { workerId, incarnation: workers.find((w) => w.workerId === workerId)?.incarnation ?? null };
}

/** What a 404 on a kill means, once GET /chaos has been read again. */
export function killGone(target: KillTarget, fresh: ChaosStatus | undefined): 'off' | 'restarted' | 'gone' {
  if (!fresh?.enabled) return 'off';
  const now = fresh.workers.find((w) => w.workerId === target.workerId);
  return now && now.incarnation !== target.incarnation ? 'restarted' : 'gone';
}

/** Why the chaos buttons are disabled, or null when they can be used. */
export function chaosBlocked(status: ChaosStatus, runFinished: boolean): string | null {
  if (status.stallInProgress) return 'The database is stalled right now. Wait for the lock to be released.';
  if (runFinished) return 'This run has finished: start another one to try chaos on it.';
  return null;
}

/** Keys of this run's running tasks on `workerId`, for the menu and the confirmation. */
export function tasksOnWorker(run: RunDetail, workerId: string | null): string[] {
  if (!workerId) return [];
  return run.tasks.filter((t) => t.state === 'RUNNING' && t.workerId === workerId).map((t) => t.key);
}

/**
 * What went wrong with a chaos request, in words an operator can act on. A 404 means chaos was switched
 * off, or (when the API still says it is on) that the worker is no longer live.
 */
export function describeChaosError(
  error: unknown,
  context: { chaosStillOn?: boolean; worker?: string | null; restarted?: boolean } = {},
): { message: string; disabled: boolean } {
  if (error instanceof ApiError) {
    if (error.status === 404) {
      if (context.chaosStillOn && context.worker && context.restarted) {
        return {
          message: `${context.worker} restarted since you picked it (a new incarnation), so nothing was killed. Kill it again to stop the new one.`,
          disabled: false,
        };
      }
      if (context.chaosStillOn && context.worker) {
        return { message: `${context.worker} is no longer live, so there was nothing to kill. Pick another worker.`, disabled: false };
      }
      return { message: 'Chaos is switched off on this API, so nothing was done.', disabled: true };
    }
    if (error.status === 429) {
      const wait = error.retryAfter;
      return {
        message: wait && wait > 0 ? `Too many chaos actions in a row. Try again in ${wait} s.` : 'Too many chaos actions in a row. Wait a moment and try again.',
        disabled: false,
      };
    }
    if (error.status === 409) return { message: 'A database stall is still in progress. Try again once it ends.', disabled: false };
    if (error.status === 401) return { message: 'Your session has ended. Sign in again to use chaos.', disabled: false };
  }
  return { message: describeError(error), disabled: false };
}
