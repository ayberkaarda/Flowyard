/**
 * Task lifecycle as defined by the engine:
 * PENDING -> READY -> RUNNING -> SUCCEEDED | FAILED_RETRYABLE -> READY ... | DEAD | CANCELLED.
 * Tasks downstream of a DEAD task become UPSTREAM_FAILED.
 */
export const TASK_STATES = [
  'PENDING',
  'READY',
  'RUNNING',
  'SUCCEEDED',
  'FAILED_RETRYABLE',
  'DEAD',
  'CANCELLED',
  'UPSTREAM_FAILED',
] as const;

export type TaskState = (typeof TASK_STATES)[number];

export interface TaskStateMeta {
  /** Human label shown in badges and the legend. */
  label: string;
  /** One-line explanation of what the state means operationally. */
  description: string;
  /** CSS custom-property stem, e.g. `--state-running` (+ `-bg`, `-line`). */
  token: string;
  /** True when the task can still make progress without manual action. */
  active: boolean;
  /** True when the state is final for the current attempt chain. */
  terminal: boolean;
}

export const TASK_STATE_META: Record<TaskState, TaskStateMeta> = {
  PENDING: {
    label: 'Pending',
    description: 'Waiting for upstream tasks to succeed',
    token: '--state-pending',
    active: true,
    terminal: false,
  },
  READY: {
    label: 'Ready',
    description: 'Queued and claimable by any worker',
    token: '--state-ready',
    active: true,
    terminal: false,
  },
  RUNNING: {
    label: 'Running',
    description: 'Leased by a worker, heartbeating',
    token: '--state-running',
    active: true,
    terminal: false,
  },
  SUCCEEDED: {
    label: 'Succeeded',
    description: 'Completed with a valid lease token',
    token: '--state-succeeded',
    active: false,
    terminal: true,
  },
  FAILED_RETRYABLE: {
    label: 'Retrying',
    description: 'Attempt failed; backing off to retry',
    token: '--state-failed-retryable',
    active: true,
    terminal: false,
  },
  DEAD: {
    label: 'Dead',
    description: 'Out of attempts; parked in dead letters',
    token: '--state-dead',
    active: false,
    terminal: true,
  },
  CANCELLED: {
    label: 'Cancelled',
    description: 'Stopped by a run cancellation',
    token: '--state-cancelled',
    active: false,
    terminal: true,
  },
  UPSTREAM_FAILED: {
    label: 'Upstream failed',
    description: 'Skipped because a parent task is dead',
    token: '--state-upstream-failed',
    active: false,
    terminal: true,
  },
};

export function isTaskState(value: unknown): value is TaskState {
  return typeof value === 'string' && (TASK_STATES as readonly string[]).includes(value);
}

/** CSS variable references for a state, ready to drop into inline styles. */
export function stateColors(state: TaskState): { fg: string; bg: string; line: string } {
  const { token } = TASK_STATE_META[state];
  return { fg: `var(${token})`, bg: `var(${token}-bg)`, line: `var(${token}-line)` };
}
