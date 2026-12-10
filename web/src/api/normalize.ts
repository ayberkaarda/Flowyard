import { isTaskState } from '../domain/taskState';
import type {
  AttemptSummary,
  LogLine,
  LogPage,
  RunDetail,
  RunEdge,
  RunFanOut,
  RunSummary,
  RunTask,
  RunHistoryMeta,
  RunRerunOrigin,
  RunRerunRef,
  RunTrigger,
  TaskCopiedFrom,
  TaskDetail,
  TaskFanOut,
} from './types';

/**
 * The API is read through these small normalisers so the UI copes with optional fields
 * (and with `key` vs `taskKey`) without sprinkling checks through the components.
 */
type Obj = Record<string, unknown>;

export function obj(value: unknown): Obj {
  return typeof value === 'object' && value !== null && !Array.isArray(value) ? (value as Obj) : {};
}

export function arr(value: unknown): unknown[] {
  return Array.isArray(value) ? value : [];
}

function str(value: unknown, fallback = ''): string {
  return typeof value === 'string' ? value : fallback;
}

function strOrNull(value: unknown): string | null {
  return typeof value === 'string' && value !== '' ? value : null;
}

function priorityOrNull(value: unknown): number | null {
  return typeof value === 'number' && Number.isInteger(value) && value >= 0 && value <= 9 ? value : null;
}

function num(value: unknown, fallback = 0): number {
  return typeof value === 'number' && Number.isFinite(value) ? value : fallback;
}

function firstOf(o: Obj, ...keys: string[]): unknown {
  for (const k of keys) if (o[k] !== undefined && o[k] !== null) return o[k];
  return undefined;
}

export function counts(value: unknown): Record<string, number> {
  const out: Record<string, number> = {};
  for (const [k, v] of Object.entries(obj(value))) if (typeof v === 'number') out[k] = v;
  return out;
}

export function toTask(raw: unknown): RunTask {
  const o = obj(raw);
  const state = o.state;
  return {
    id: str(o.id),
    key: str(firstOf(o, 'key', 'taskKey')),
    handler: str(o.handler),
    state: isTaskState(state) ? state : 'PENDING',
    attempt: num(o.attempt),
    maxAttempts: num(o.maxAttempts, 1),
    workerId: strOrNull(o.workerId),
    leaseUntil: strOrNull(o.leaseUntil),
    availableAt: strOrNull(o.availableAt),
    error: strOrNull(o.error),
    idempotencyKey: strOrNull(o.idempotencyKey),
    createdAt: strOrNull(o.createdAt),
    updatedAt: strOrNull(o.updatedAt),
    startedAt: strOrNull(o.startedAt),
    finishedAt: strOrNull(o.finishedAt),
    leaseRenewedAt: null,
    fanOut: toTaskFanOut(o.fanOut),
    copiedFrom: toCopiedFrom(o.copiedFrom),
  };
}

export function toCopiedFrom(value: unknown): TaskCopiedFrom | null {
  const o = obj(value);
  const runId = str(o.runId);
  const taskId = str(o.taskId);
  return runId && taskId ? { runId, taskId } : null;
}

export function toRerunOrigin(value: unknown): RunRerunOrigin | null {
  const o = obj(value);
  const sourceRunId = str(o.sourceRunId);
  if (!sourceRunId) return null;
  return {
    sourceRunId,
    fromTaskKey: str(o.fromTaskKey),
    fromTaskId: str(o.fromTaskId),
    copied: num(o.copied),
    rerun: num(o.rerun),
    run: num(o.run),
    dropped: num(o.dropped),
    createdAt: strOrNull(o.createdAt),
  };
}

export function toRerunRefs(value: unknown): RunRerunRef[] {
  return arr(value)
    .map((raw) => {
      const o = obj(raw);
      return { runId: str(o.runId), fromTaskKey: str(o.fromTaskKey), state: str(o.state, 'RUNNING'), createdAt: strOrNull(o.createdAt) };
    })
    .filter((r) => r.runId !== '');
}

export function toHistoryMeta(value: unknown): RunHistoryMeta | null {
  if (typeof value !== 'object' || value === null || Array.isArray(value)) return null;
  const o = obj(value);
  const truncated = o.truncatedAfterSeq;
  return {
    recorded: o.recorded === true,
    replayable: o.replayable === true,
    firstSeq: num(o.firstSeq),
    lastSeq: num(o.lastSeq),
    lastTx: num(o.lastTx),
    truncatedAfterSeq: typeof truncated === 'number' && Number.isFinite(truncated) ? truncated : null,
  };
}

export function toTaskFanOut(value: unknown): TaskFanOut | null {
  const o = obj(value);
  const key = str(o.key);
  const index = o.index;
  if (!key || typeof index !== 'number' || !Number.isInteger(index) || index < 0) return null;
  return { key, index };
}

export function toFanOut(raw: unknown): RunFanOut {
  const o = obj(raw);
  const count = o.count;
  const expanded = o.expanded === true;
  return {
    key: str(o.key),
    from: str(o.from),
    path: str(o.path, '$'),
    handler: str(o.handler),
    maxAttempts: num(o.maxAttempts, 1),
    maxItems: num(o.maxItems, 0),
    joins: arr(o.joins).filter((j): j is string => typeof j === 'string'),
    expanded,
    count: expanded && typeof count === 'number' && Number.isFinite(count) ? count : null,
  };
}

export function toRunDetail(raw: unknown): RunDetail {
  const o = obj(raw);
  const wf = obj(o.workflow);
  const tasks = arr(o.tasks).map(toTask);
  const edges: RunEdge[] = arr(o.edges).map((e) => {
    const eo = obj(e);
    return { parent: str(eo.parent), child: str(eo.child), fanOut: strOrNull(eo.fanOut) };
  });
  return {
    id: str(o.id),
    workflow: { id: str(wf.id), name: str(wf.name), version: num(wf.version, 1) },
    state: str(o.state, 'RUNNING'),
    params: o.params ?? null,
    createdAt: str(o.createdAt),
    finishedAt: strOrNull(o.finishedAt),
    taskCounts: countTasks(tasks),
    tasks,
    edges,
    fanOuts: arr(o.fanOuts).map(toFanOut).filter((f) => f.key !== ''),
    trigger: toRunTrigger(o.trigger),
    rerun: toRerunOrigin(o.rerun),
    reruns: toRerunRefs(o.reruns),
    history: toHistoryMeta(o.history),
    tenant: strOrNull(o.tenant),
    priority: priorityOrNull(o.priority),
  };
}

const SOURCES = ['SCHEDULE', 'CATCH_UP', 'MANUAL', 'WEBHOOK'] as const;

export function toRunTrigger(raw: unknown): RunTrigger | null {
  const o = obj(raw);
  const id = str(o.id);
  const source = SOURCES.find((s) => s === o.source);
  if (!id || !source) return null;
  return {
    id,
    name: str(o.name, id),
    kind: o.kind === 'WEBHOOK' ? 'WEBHOOK' : 'CRON',
    firingId: typeof o.firingId === 'number' ? o.firingId : null,
    source,
    scheduledFor: strOrNull(o.scheduledFor),
  };
}

export function countTasks(tasks: { state: string }[]): Record<string, number> {
  const out: Record<string, number> = {};
  for (const t of tasks) out[t.state] = (out[t.state] ?? 0) + 1;
  return out;
}

export function toRunSummary(raw: unknown): RunSummary {
  const o = obj(raw);
  return {
    id: str(o.id),
    workflowName: str(o.workflowName),
    workflowVersion: num(o.workflowVersion, 1),
    state: str(o.state, 'RUNNING'),
    createdAt: str(o.createdAt),
    finishedAt: strOrNull(o.finishedAt),
    taskCounts: counts(o.taskCounts),
    tenant: strOrNull(o.tenant),
    priority: priorityOrNull(o.priority),
  };
}

export function toAttempt(raw: unknown): AttemptSummary {
  const o = obj(raw);
  return {
    attempt: num(firstOf(o, 'attempt', 'number')),
    firstTs: strOrNull(firstOf(o, 'firstTs', 'firstLogTs', 'firstLogAt', 'startedAt', 'from')),
    lastTs: strOrNull(firstOf(o, 'lastTs', 'lastLogTs', 'lastLogAt', 'endedAt', 'to')),
    workerId: strOrNull(o.workerId),
    outcome: strOrNull(o.outcome),
    reason: strOrNull(o.reason),
  };
}

export function toTaskDetail(raw: unknown): TaskDetail {
  const o = obj(raw);
  return {
    ...toTask(raw),
    runId: str(o.runId),
    input: o.input ?? null,
    output: o.output ?? null,
    attempts: arr(o.attempts)
      .map(toAttempt)
      .filter((a) => a.attempt > 0)
      .sort((a, b) => b.attempt - a.attempt),
  };
}

export function toLogLine(raw: unknown): LogLine {
  const o = obj(raw);
  return {
    id: num(o.id),
    attempt: num(o.attempt),
    ts: str(o.ts),
    level: str(o.level, 'INFO').toUpperCase(),
    message: str(o.message),
  };
}

export function toLogPage(raw: unknown): LogPage {
  const o = obj(raw);
  const next = o.nextAfterId;
  return {
    items: arr(o.items).map(toLogLine),
    nextAfterId: typeof next === 'number' ? next : null,
  };
}
