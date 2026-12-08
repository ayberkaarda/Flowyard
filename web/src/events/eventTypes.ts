import { isTaskState, type TaskState } from '../domain/taskState';
import { obj } from '../api/normalize';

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

export type FlowEvent = TaskStateChanged | TaskLeaseRenewed | TaskLog | RunStateChanged;

export const EVENT_NAMES = ['task.state_changed', 'task.lease_renewed', 'task.log', 'run.state_changed', 'run.finished'] as const;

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
  const runId = s(o.runId);
  if (!runId) return null;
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
    case 'run.state_changed':
    case 'run.finished':
      if (!s(o.state)) return null;
      return { type: 'run.state_changed', runId, state: s(o.state), previousState: sn(o.previousState), ts: s(o.ts) };
    default:
      return null;
  }
}
