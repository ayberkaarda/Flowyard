import { isTaskState, type TaskState } from '../domain/taskState';
import { obj } from '../api/normalize';
import { isTriggerKind, toFiring, type Firing, type TriggerKind } from '../api/triggers';

export interface TaskStateChanged {
  type: 'task.state_changed';
  runId: string;
  taskId: string;
  taskKey: string;
  state: TaskState;
  previousState: TaskState | null;
  attempt: number;
  workerId: string | null;
  leaseUntil: string | null;
  availableAt: string | null;
  error: string | null;
  ts: string;
}

export interface TaskLeaseRenewed {
  type: 'task.lease_renewed';
  runId: string;
  taskId: string;
  taskKey: string;
  workerId: string | null;
  leaseUntil: string | null;
  ts: string;
}

export interface TaskLog {
  type: 'task.log';
  runId: string;
  taskId: string;
  taskKey: string;
  id: number;
  attempt: number;
  ts: string;
  level: string;
  message: string;
}

export interface RunStateChanged {
  type: 'run.state_changed';
  runId: string;
  state: string;
  previousState: string | null;
  ts: string;
}

/** A re-run was created from a run at rest (ADR 0009). Reaches streams filtered on either run. */
export interface RunRerunCreated {
  type: 'run.rerun_created';
  runId: string;
  sourceRunId: string;
  fromTaskKey: string;
  ts: string;
}

/** A fan-out was materialised: its children exist now, all READY at attempt 0. Sent once per fan-out. */
export interface RunGraphExtended {
  type: 'run.graph_extended';
  runId: string;
  /** The fan-out key. */
  fanOut: string;
  /** The task whose output held the items. */
  source: string;
  joins: string[];
  count: number;
  handler: string;
  maxAttempts: number;
  /** The new tasks in index order. Edges are implied: source -> task, task -> each join. */
  tasks: { id: string; key: string; index: number; idempotencyKey: string | null }[];
  ts: string;
}

export type ChaosKind = 'worker.kill' | 'database.stall';

/** A chaos action the API carried out. It belongs to no run: the stream sends it to every listener. */
export interface ChaosInjected {
  type: 'chaos.injected';
  /** The API's id for the action; the 202 answer to the request carries the same one. */
  id: string | null;
  kind: ChaosKind;
  /** The killed worker's id, or the database for a stall. */
  target: string | null;
  seconds: number | null;
  ts: string;
}

/** A replica started a new term as control-plane leader. No run: every stream receives it. */
export interface LeaderChanged {
  type: 'leader.changed';
  /** Terms started so far; strictly increasing, so a lower or equal epoch is old news. */
  epoch: number;
  /** The new leader. */
  instanceId: string;
  /** When the term began, by the database clock. */
  ts: string;
}

/** A trigger fired: one firing row, complete. Carries everything a client needs to add the history row. */
export interface TriggerFired {
  type: 'trigger.fired';
  triggerId: string;
  triggerName: string;
  kind: TriggerKind;
  firing: Firing;
  /** The trigger's next slot after this firing (null for webhooks and exhausted schedules). */
  nextFireAt: string | null;
  ts: string;
}

export type TriggerChange = 'created' | 'updated' | 'paused' | 'resumed' | 'deleted' | 'secret_rotated';

/** A user change to a trigger. Firings never send it. */
export interface TriggerChanged {
  type: 'trigger.changed';
  triggerId: string;
  name: string;
  kind: TriggerKind;
  change: TriggerChange;
  enabled: boolean;
  nextFireAt: string | null;
  ts: string;
}

export type TenantChange = 'created' | 'updated' | 'deleted';

/** A tenant's weight was set or removed (ADR 0010). On delete `weight` is the one that now applies, 1. */
export interface TenantChanged {
  type: 'tenant.changed';
  tenant: string;
  weight: number;
  change: TenantChange;
  ts: string;
}

const TRIGGER_CHANGES: readonly string[] = ['created', 'updated', 'paused', 'resumed', 'deleted', 'secret_rotated'];

export type FlowEvent =
  | TaskStateChanged
  | TaskLeaseRenewed
  | TaskLog
  | RunStateChanged
  | RunGraphExtended
  | RunRerunCreated
  | ChaosInjected
  | LeaderChanged
  | TriggerFired
  | TriggerChanged
  | TenantChanged;

export const EVENT_NAMES = [
  'task.state_changed',
  'task.lease_renewed',
  'task.log',
  'run.state_changed',
  'run.finished',
  'run.graph_extended',
  'run.rerun_created',
  'chaos.injected',
  'leader.changed',
  'trigger.fired',
  'trigger.changed',
  'tenant.changed',
] as const;

export function isChaosKind(value: unknown): value is ChaosKind {
  return value === 'worker.kill' || value === 'database.stall';
}

const s = (v: unknown): string => (typeof v === 'string' ? v : '');
const sn = (v: unknown): string | null => (typeof v === 'string' && v !== '' ? v : null);
const n = (v: unknown): number => (typeof v === 'number' && Number.isFinite(v) ? v : 0);

/** Turns one SSE message into a typed event, or null when it is not one the dashboard understands. */
export function parseEvent(name: string, data: string): FlowEvent | null {
  let raw: unknown;
  try {
    raw = JSON.parse(data) as unknown;
  } catch {
    return null;
  }
  const o = obj(raw);
  if (name === 'chaos.injected') {
    if (!isChaosKind(o.kind) || !s(o.ts)) return null;
    const seconds = typeof o.seconds === 'number' && Number.isFinite(o.seconds) ? o.seconds : null;
    const id = typeof o.id === 'number' || typeof o.id === 'string' ? String(o.id) : null;
    return { type: name, id, kind: o.kind, target: sn(o.target), seconds, ts: s(o.ts) };
  }
  if (name === 'leader.changed') {
    const epoch = o.epoch;
    if (typeof epoch !== 'number' || !Number.isInteger(epoch) || epoch < 1 || !s(o.instanceId)) return null;
    return { type: name, epoch, instanceId: s(o.instanceId), ts: s(o.ts) };
  }
  if (name === 'trigger.fired') {
    const triggerId = s(o.triggerId);
    const firing = toFiring(o, triggerId);
    if (!triggerId || !firing || !isTriggerKind(o.kind)) return null;
    return { type: name, triggerId, triggerName: s(o.triggerName), kind: o.kind, firing, nextFireAt: sn(o.nextFireAt), ts: s(o.ts) };
  }
  if (name === 'trigger.changed') {
    const triggerId = s(o.triggerId);
    const change = o.change;
    if (!triggerId || typeof change !== 'string' || !TRIGGER_CHANGES.includes(change) || !isTriggerKind(o.kind)) return null;
    return {
      type: name,
      triggerId,
      name: s(o.name),
      kind: o.kind,
      change: change as TriggerChange,
      enabled: o.enabled !== false,
      nextFireAt: sn(o.nextFireAt),
      ts: s(o.ts),
    };
  }
  if (name === 'tenant.changed') {
    const tenant = s(o.tenant);
    const change = o.change;
    const weight = o.weight;
    if (!tenant || (change !== 'created' && change !== 'updated' && change !== 'deleted')) return null;
    if (typeof weight !== 'number' || !Number.isInteger(weight) || weight < 1) return null;
    return { type: name, tenant, weight, change, ts: s(o.ts) };
  }
  const runId = s(o.runId);
  if (!runId) return null;
  if (name === 'run.rerun_created') {
    const sourceRunId = s(o.sourceRunId);
    if (!sourceRunId) return null;
    return { type: name, runId, sourceRunId, fromTaskKey: s(o.fromTaskKey), ts: s(o.ts) };
  }
  switch (name) {
    case 'task.state_changed': {
      if (!isTaskState(o.state)) return null;
      return {
        type: name,
        runId,
        taskId: s(o.taskId),
        taskKey: s(o.taskKey),
        state: o.state,
        previousState: isTaskState(o.previousState) ? o.previousState : null,
        attempt: n(o.attempt),
        workerId: sn(o.workerId),
        leaseUntil: sn(o.leaseUntil),
        availableAt: sn(o.availableAt),
        error: sn(o.error),
        ts: s(o.ts),
      };
    }
    case 'task.lease_renewed':
      return {
        type: name,
        runId,
        taskId: s(o.taskId),
        taskKey: s(o.taskKey),
        workerId: sn(o.workerId),
        leaseUntil: sn(o.leaseUntil),
        ts: s(o.ts),
      };
    case 'task.log':
      return {
        type: name,
        runId,
        taskId: s(o.taskId),
        taskKey: s(o.taskKey),
        id: n(o.id),
        attempt: n(o.attempt),
        ts: s(o.ts),
        level: s(o.level).toUpperCase() || 'INFO',
        message: s(o.message),
      };
    case 'run.graph_extended': {
      const fanOut = s(o.fanOut);
      const source = s(o.source);
      if (!fanOut || !source || !Array.isArray(o.tasks)) return null;
      const tasks: RunGraphExtended['tasks'] = [];
      for (const raw of o.tasks) {
        const t = obj(raw);
        const index = t.index;
        if (!s(t.id) || !s(t.key) || typeof index !== 'number' || !Number.isInteger(index) || index < 0) return null;
        tasks.push({ id: s(t.id), key: s(t.key), index, idempotencyKey: sn(t.idempotencyKey) });
      }
      tasks.sort((a, b) => a.index - b.index);
      const joins = Array.isArray(o.joins) ? o.joins.filter((j): j is string => typeof j === 'string' && j !== '') : [];
      const count = typeof o.count === 'number' && Number.isInteger(o.count) && o.count >= 0 ? o.count : tasks.length;
      const maxAttempts = typeof o.maxAttempts === 'number' && o.maxAttempts > 0 ? o.maxAttempts : 1;
      return { type: name, runId, fanOut, source, joins, count, handler: s(o.handler), maxAttempts, tasks, ts: s(o.ts) };
    }
    case 'run.state_changed':
    case 'run.finished':
      if (!s(o.state)) return null;
      return { type: 'run.state_changed', runId, state: s(o.state), previousState: sn(o.previousState), ts: s(o.ts) };
    default:
      return null;
  }
}
