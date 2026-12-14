import { countTasks } from '../api/normalize';
import type { LogLine, Page, RunDetail, RunEdge, RunFanOut, RunSummary, RunTask } from '../api/types';
import { isTerminalRunState } from '../domain/taskState';
import type { RunGraphExtended, RunStateChanged, TaskLeaseRenewed, TaskLog, TaskStateChanged } from './eventTypes';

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

/** The task after task.state_changed. Events older than what it already shows are ignored. */
function afterStateChanged(current: RunTask, event: TaskStateChanged): RunTask {
  if (time(event.ts) < time(current.updatedAt)) return current;
  const startsAttempt = event.state === 'RUNNING' && (current.state !== 'RUNNING' || event.attempt !== current.attempt);
  return {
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
}

/** The task after task.lease_renewed: the lease only ever moves forward while the task is running. */
function afterLeaseRenewed(current: RunTask, event: TaskLeaseRenewed): RunTask {
  if (current.state !== 'RUNNING') return current;
  if (time(event.leaseUntil) <= time(current.leaseUntil)) return current;
  return {
    ...current,
    leaseUntil: event.leaseUntil,
    workerId: event.workerId ?? current.workerId,
    leaseRenewedAt: event.ts || current.leaseRenewedAt,
  };
}

export type TaskEvent = TaskStateChanged | TaskLeaseRenewed;

/**
 * Applies a batch of task events in order, copying and counting the tasks once however long the batch
 * is. State changes of tasks the run does not hold go to `onMissing`.
 */
export function applyTaskEvents(run: RunDetail, events: readonly TaskEvent[], onMissing?: (event: TaskStateChanged) => void): RunDetail {
  // One event scans the tasks; a batch looks them up.
  const ids = events.length > 1 ? new Map(run.tasks.map((t, i) => [t.id, i])) : null;
  const byKey = events.length > 1 ? new Map(run.tasks.map((t, i) => [t.key, i])) : null;
  let tasks: RunTask[] | null = null;
  for (const event of events) {
    if (run.id !== event.runId) continue;
    const index = ids && byKey ? (ids.get(event.taskId) ?? byKey.get(event.taskKey) ?? -1) : findTask(run, event.taskId, event.taskKey);
    const current = (tasks ?? run.tasks)[index];
    if (!current) {
      if (event.type === 'task.state_changed') onMissing?.(event);
      continue;
    }
    const next = event.type === 'task.state_changed' ? afterStateChanged(current, event) : afterLeaseRenewed(current, event);
    if (next === current) continue;
    tasks ??= run.tasks.slice();
    tasks[index] = next;
  }
  return tasks ? { ...run, tasks, taskCounts: countTasks(tasks) } : run;
}

export const applyTaskStateChanged = (run: RunDetail, event: TaskStateChanged): RunDetail => applyTaskEvents(run, [event]);

export const applyLeaseRenewed = (run: RunDetail, event: TaskLeaseRenewed): RunDetail => applyTaskEvents(run, [event]);

export function applyRunStateChanged(run: RunDetail, event: RunStateChanged): RunDetail {
  if (run.id !== event.runId || run.state === event.state) return run;
  return {
    ...run,
    state: event.state,
    finishedAt: isTerminalRunState(event.state) ? event.ts || run.finishedAt : null,
  };
}

const edgeId = (parent: string, child: string) => `${parent}\u0000${child}`;

/**
 * Puts a fan-out's children where the contract keeps them: next to siblings already present
 * (all of them re-sorted by index), else just before the first join, else at the end.
 */
function insertChildren(tasks: readonly RunTask[], children: readonly RunTask[], fanOut: string, joins: readonly string[]): RunTask[] {
  if (children.length === 0) return tasks.slice();
  const isSibling = (t: RunTask) => t.fanOut?.key === fanOut;
  const firstSibling = tasks.findIndex(isSibling);
  if (firstSibling >= 0) {
    const siblings = [...tasks.filter(isSibling), ...children].sort((a, b) => (a.fanOut?.index ?? 0) - (b.fanOut?.index ?? 0));
    const rest = tasks.filter((t) => !isSibling(t));
    const at = tasks.slice(0, firstSibling).filter((t) => !isSibling(t)).length;
    return [...rest.slice(0, at), ...siblings, ...rest.slice(at)];
  }
  const sorted = [...children].sort((a, b) => (a.fanOut?.index ?? 0) - (b.fanOut?.index ?? 0));
  const joinAt = tasks.findIndex((t) => joins.includes(t.key));
  const at = joinAt >= 0 ? joinAt : tasks.length;
  return [...tasks.slice(0, at), ...sorted, ...tasks.slice(at)];
}

/**
 * Adds materialised children, their implied edges and the expanded fan-out entry to a run.
 * Children and edges already present are left alone, so applying the same expansion twice, or
 * after a snapshot that already holds it, returns the run unchanged (same reference).
 */
function addExpansion(run: RunDetail, entry: RunFanOut, children: readonly RunTask[], edges: readonly RunEdge[]): RunDetail {
  const ids = new Set(run.tasks.map((t) => t.id));
  const keys = new Set(run.tasks.map((t) => t.key));
  const fresh = children.filter((t) => !ids.has(t.id) && !keys.has(t.key));
  const known = new Set(run.edges.map((e) => edgeId(e.parent, e.child)));
  const newEdges: RunEdge[] = [];
  for (const edge of edges) {
    const id = edgeId(edge.parent, edge.child);
    if (known.has(id)) continue;
    known.add(id);
    newEdges.push(edge);
  }
  const index = run.fanOuts.findIndex((f) => f.key === entry.key);
  const current = run.fanOuts[index];
  let fanOuts = run.fanOuts;
  if (!current) {
    fanOuts = [...run.fanOuts, entry];
  } else if (!current.expanded || current.count !== entry.count) {
    fanOuts = run.fanOuts.slice();
    fanOuts[index] = { ...current, expanded: true, count: entry.count };
  }
  if (fresh.length === 0 && newEdges.length === 0 && fanOuts === run.fanOuts) return run;
  const joins = current?.joins ?? entry.joins;
  const tasks = fresh.length > 0 ? insertChildren(run.tasks, fresh, entry.key, joins) : run.tasks;
  return {
    ...run,
    tasks,
    edges: newEdges.length > 0 ? [...run.edges, ...newEdges] : run.edges,
    fanOuts,
    taskCounts: fresh.length > 0 ? countTasks(tasks) : run.taskCounts,
  };
}

/** The tasks a run.graph_extended event creates, exactly as the contract describes them. */
export function childrenOf(event: RunGraphExtended): RunTask[] {
  const ts = event.ts || null;
  return event.tasks.map((t) => ({
    id: t.id,
    key: t.key,
    handler: event.handler,
    state: 'READY',
    attempt: 0,
    maxAttempts: event.maxAttempts,
    workerId: null,
    leaseUntil: null,
    availableAt: ts,
    error: null,
    idempotencyKey: t.idempotencyKey,
    createdAt: ts,
    updatedAt: ts,
    startedAt: null,
    finishedAt: null,
    leaseRenewedAt: null,
    fanOut: { key: event.fanOut, index: t.index },
  }));
}

/**
 * Applies run.graph_extended: appends the children that are not present yet, the edges
 * source -> child and child -> each join, and marks the fan-out expanded with its count.
 * Idempotent: a second copy, or one arriving after a snapshot that holds the children, is a no-op.
 */
export function applyGraphExtended(run: RunDetail, event: RunGraphExtended): RunDetail {
  if (run.id !== event.runId) return run;
  const existing = run.fanOuts.find((f) => f.key === event.fanOut);
  const joins = existing?.joins.length ? existing.joins : event.joins;
  const entry: RunFanOut = existing
    ? { ...existing, expanded: true, count: event.count }
    : {
        key: event.fanOut,
        from: event.source,
        path: '$',
        handler: event.handler,
        maxAttempts: event.maxAttempts,
        maxItems: event.count,
        joins,
        expanded: true,
        count: event.count,
      };
  const edges: RunEdge[] = [];
  for (const t of event.tasks) {
    edges.push({ parent: event.source, child: t.key, fanOut: null });
    for (const join of joins) edges.push({ parent: t.key, child: join, fanOut: null });
  }
  return addExpansion(run, entry, childrenOf(event), edges);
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
  let merged: RunDetail = { ...fresh, tasks, taskCounts: countTasks(tasks) };
  // An expansion never goes away (a source that materialised cannot run again), so a snapshot
  // read just before it keeps the children the stream already delivered.
  for (const kept of previous.fanOuts) {
    if (!kept.expanded) continue;
    const now = merged.fanOuts.find((f) => f.key === kept.key);
    if (now?.expanded) continue;
    const children = previous.tasks.filter((t) => t.fanOut?.key === kept.key);
    const childKeys = new Set(children.map((t) => t.key));
    const edges = previous.edges.filter((e) => e.fanOut === null && (childKeys.has(e.parent) || childKeys.has(e.child)));
    merged = addExpansion(merged, now ? { ...now, expanded: true, count: kept.count } : kept, children, edges);
  }
  return merged;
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

/**
 * A fan-out adds rows to a run, but the list cannot tell whether its counts were read before
 * or after the commit that added them, so it never adds them itself: a listed run is read again.
 * The page is returned unchanged; `refetch` says whether it holds the run.
 */
export function applyGraphExtendedToList(page: Page<RunSummary>, event: RunGraphExtended): { page: Page<RunSummary>; refetch: boolean } {
  return { page, refetch: page.items.some((r) => r.id === event.runId) };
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
