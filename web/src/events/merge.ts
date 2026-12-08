import { countTasks } from '../api/normalize';
import type { LogLine, Page, RunDetail, RunSummary, RunTask } from '../api/types';
import { isTerminalRunState } from '../domain/taskState';
import type { RunStateChanged, TaskLeaseRenewed, TaskLog, TaskStateChanged } from './eventTypes';

/**
 * Pure functions that fold live events into cached API snapshots. Each returns the input
 * unchanged (same reference) when the event does not apply, so React Query skips re-renders.
 */

const time = (iso: string | null | undefined): number => {
  if (!iso) return Number.NEGATIVE_INFINITY;
  const t = Date.parse(iso);
  return Number.isNaN(t) ? Number.NEGATIVE_INFINITY : t;
};

function findTask(run: RunDetail, taskId: string, taskKey: string): number {
  const byId = taskId ? run.tasks.findIndex((t) => t.id === taskId) : -1;
  return byId >= 0 ? byId : run.tasks.findIndex((t) => t.key === taskKey);
}

function replaceTask(run: RunDetail, index: number, task: RunTask): RunDetail {
  const tasks = run.tasks.slice();
  tasks[index] = task;
  return { ...run, tasks, taskCounts: countTasks(tasks) };
}

/** Applies task.state_changed. Events older than what the snapshot already shows are ignored. */
export function applyTaskStateChanged(run: RunDetail, event: TaskStateChanged): RunDetail {
  if (run.id !== event.runId) return run;
  const index = findTask(run, event.taskId, event.taskKey);
  const current = run.tasks[index];
  if (!current) return run;
  if (time(event.ts) < time(current.updatedAt)) return run;

  const startsAttempt = event.state === 'RUNNING' && (current.state !== 'RUNNING' || event.attempt !== current.attempt);
  const next: RunTask = {
    ...current,
    state: event.state,
    attempt: event.attempt,
    workerId: event.workerId,
    leaseUntil: event.leaseUntil,
    availableAt: event.availableAt,
    error: event.error,
    updatedAt: event.ts || current.updatedAt,
    startedAt: startsAttempt ? event.ts : current.startedAt,
    finishedAt: event.state === 'SUCCEEDED' || event.state === 'DEAD' ? event.ts : current.finishedAt,
    leaseRenewedAt: startsAttempt ? event.ts : event.state === 'RUNNING' ? current.leaseRenewedAt : null,
  };
  return replaceTask(run, index, next);
}

/** Applies task.lease_renewed: the lease only ever moves forward while the task is running. */
export function applyLeaseRenewed(run: RunDetail, event: TaskLeaseRenewed): RunDetail {
  if (run.id !== event.runId) return run;
  const index = findTask(run, event.taskId, event.taskKey);
  const current = run.tasks[index];
  if (current?.state !== 'RUNNING') return run;
  if (time(event.leaseUntil) <= time(current.leaseUntil)) return run;
  return replaceTask(run, index, {
    ...current,
    leaseUntil: event.leaseUntil,
    workerId: event.workerId ?? current.workerId,
    leaseRenewedAt: event.ts || current.leaseRenewedAt,
  });
}

export function applyRunStateChanged(run: RunDetail, event: RunStateChanged): RunDetail {
  if (run.id !== event.runId || run.state === event.state) return run;
  return {
    ...run,
    state: event.state,
    finishedAt: isTerminalRunState(event.state) ? event.ts || run.finishedAt : null,
  };
}

/**
 * Where a task is in its life, as a number that only grows while the engine drives it:
 * READY before attempt n+1 is 2n, RUNNING attempt n is 2n-1, and an attempt's end (success,
 * dead letter, or back to READY for a retry) is 2n. Only an operator requeue resets it, and
 * that also moves the task's timestamp forward.
 */
export function progressOf(task: Pick<RunTask, 'state' | 'attempt'>): number {
  const a = Math.max(0, task.attempt);
  switch (task.state) {
    case 'PENDING':
      return -2;
    case 'UPSTREAM_FAILED':
      return -1;
    case 'RUNNING':
      return 2 * a - 1;
    case 'CANCELLED':
      return 2 * a + 0.5;
    default:
      return 2 * a;
  }
}

/**
 * Folds a freshly fetched snapshot into what the cache already holds. The snapshot wins unless
 * the cached task is both later in time and further along in its life: that is a live event the
 * slower REST read had not seen yet. Requiring both keeps the merge right when the two clocks
 * disagree (a newer snapshot with an earlier timestamp) and after a requeue resets a task.
 */
export function mergeRunSnapshot(previous: RunDetail | undefined, fresh: RunDetail): RunDetail {
  if (previous?.id !== fresh.id) return fresh;
  const byId = new Map(previous.tasks.map((t) => [t.id, t]));
  const tasks: RunTask[] = [];
  for (const task of fresh.tasks) {
    const cached = byId.get(task.id);
    if (!cached) {
      tasks.push(task);
    } else if (time(cached.updatedAt) > time(task.updatedAt) && progressOf(cached) > progressOf(task)) {
      tasks.push(cached);
    } else {
      const sameAttempt = cached.state === task.state && cached.attempt === task.attempt;
      tasks.push(sameAttempt ? { ...task, leaseRenewedAt: cached.leaseRenewedAt } : task);
    }
  }
  return { ...fresh, tasks, taskCounts: countTasks(tasks) };
}

/** Moves one task between state buckets in the runs list. Returns `known: false` for unseen runs. */
export function applyTaskStateToList(
  page: Page<RunSummary>,
  event: TaskStateChanged,
): { page: Page<RunSummary>; known: boolean } {
  const index = page.items.findIndex((r) => r.id === event.runId);
  const run = page.items[index];
  if (!run) return { page, known: false };
  const from = event.previousState;
  if (from === event.state) return { page, known: true };
  if (from && (run.taskCounts[from] ?? 0) === 0) {
    // The list never saw the previous state, so the counts would drift: leave them for a refetch.
    return { page, known: true };
  }
  const taskCounts: Record<string, number> = {};
  for (const [state, count] of Object.entries(run.taskCounts)) {
    const next = state === from ? count - 1 : count;
    if (next > 0) taskCounts[state] = next;
  }
  taskCounts[event.state] = (taskCounts[event.state] ?? 0) + 1;
  const items = page.items.slice();
  items[index] = { ...run, taskCounts };
  return { page: { ...page, items }, known: true };
}

export function applyRunStateToList(
  page: Page<RunSummary>,
  event: RunStateChanged,
): { page: Page<RunSummary>; known: boolean } {
  const index = page.items.findIndex((r) => r.id === event.runId);
  const run = page.items[index];
  if (!run) return { page, known: false };
  if (run.state === event.state) return { page, known: true };
  const items = page.items.slice();
  items[index] = {
    ...run,
    state: event.state,
    finishedAt: isTerminalRunState(event.state) ? event.ts || run.finishedAt : null,
  };
  return { page: { ...page, items }, known: true };
}

/** Merges log lines by id, keeping ascending order. Duplicates (REST page plus live line) collapse. */
export function mergeLogLines(existing: LogLine[] | undefined, incoming: LogLine[]): LogLine[] {
  if (!existing?.length) return [...incoming].sort((a, b) => a.id - b.id);
  if (!incoming.length) return existing;
  const last = existing[existing.length - 1];
  // Fast path for the live case: one new line past the end.
  if (incoming.length === 1 && last && incoming[0] && incoming[0].id > last.id) return [...existing, incoming[0]];
  const byId = new Map(existing.map((l) => [l.id, l]));
  let changed = false;
  for (const line of incoming) {
    if (!byId.has(line.id)) {
      byId.set(line.id, line);
      changed = true;
    }
  }
  return changed ? [...byId.values()].sort((a, b) => a.id - b.id) : existing;
}

export function logLineFromEvent(event: TaskLog): LogLine {
  return { id: event.id, attempt: event.attempt, ts: event.ts, level: event.level, message: event.message };
}
