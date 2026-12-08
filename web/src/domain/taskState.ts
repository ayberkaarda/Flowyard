/**
 * Task lifecycle as stored by the engine:
 * PENDING -> READY -> RUNNING -> SUCCEEDED, or back to READY (with a backoff) for another attempt,
 * or DEAD once attempts run out. Tasks downstream of a DEAD task become UPSTREAM_FAILED.
 * FAILED_RETRYABLE is accepted for completeness; the engine currently models a retry as READY.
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

/** What the dashboard shows. One visual state per entry, each with its own colour and glyph. */
export const DISPLAY_STATES = [
  'succeeded',
  'running',
  'ready',
  'retry',
  'pending',
  'dead',
  'upstream',
  'cancelled',
] as const;

export type DisplayState = (typeof DISPLAY_STATES)[number];

export interface DisplayStateMeta {
  label: string;
  /** What carries the state when colour is not perceived. */
  cue: string;
}

export const DISPLAY_STATE_META: Record<DisplayState, DisplayStateMeta> = {
  succeeded: { label: 'Succeeded', cue: 'Check' },
  running: { label: 'Running', cue: 'Half-filled disc; pulses while live' },
  ready: { label: 'Ready', cue: 'Ring with centre dot' },
  retry: { label: 'Retrying', cue: 'Retry arrow; shows the countdown' },
  pending: { label: 'Pending', cue: 'Dashed ring, no fill' },
  dead: { label: 'Dead', cue: 'Cross; red text label' },
  upstream: { label: 'Upstream failed', cue: 'Arrow up to a bar; hatched fill' },
  cancelled: { label: 'Cancelled', cue: 'Slashed ring; label struck through' },
};

export function isTaskState(value: unknown): value is TaskState {
  return typeof value === 'string' && (TASK_STATES as readonly string[]).includes(value);
}

export interface StateInputs {
  state: TaskState;
  attempt: number;
  availableAt?: string | null;
}

/**
 * Maps an engine state to what the operator sees. A READY task that has already been attempted
 * and is still inside its backoff window is shown as retrying, so the countdown is visible.
 */
export function displayStateOf(task: StateInputs, now: number = Date.now()): DisplayState {
  switch (task.state) {
    case 'SUCCEEDED':
      return 'succeeded';
    case 'RUNNING':
      return 'running';
    case 'FAILED_RETRYABLE':
      return 'retry';
    case 'READY': {
      const available = task.availableAt ? Date.parse(task.availableAt) : NaN;
      return task.attempt >= 1 && Number.isFinite(available) && available > now ? 'retry' : 'ready';
    }
    case 'PENDING':
      return 'pending';
    case 'DEAD':
      return 'dead';
    case 'UPSTREAM_FAILED':
      return 'upstream';
    case 'CANCELLED':
      return 'cancelled';
  }
}

/** Display state for a whole run (the run table and the run header chip). */
export type RunState = 'PENDING' | 'RUNNING' | 'SUCCEEDED' | 'FAILED' | 'CANCELLED';

export const RUN_STATE_META: Record<RunState, { label: string; display: DisplayState }> = {
  PENDING: { label: 'Pending', display: 'pending' },
  RUNNING: { label: 'Running', display: 'running' },
  SUCCEEDED: { label: 'Succeeded', display: 'succeeded' },
  FAILED: { label: 'Failed', display: 'dead' },
  CANCELLED: { label: 'Cancelled', display: 'cancelled' },
};

export function runStateMeta(state: string): { label: string; display: DisplayState } {
  return state in RUN_STATE_META
    ? RUN_STATE_META[state as RunState]
    : { label: state.charAt(0) + state.slice(1).toLowerCase(), display: 'pending' };
}

export function isTerminalRunState(state: string): boolean {
  return state === 'SUCCEEDED' || state === 'FAILED' || state === 'CANCELLED';
}

/** Order used by legends and compact strips: progress first, then trouble. */
export const ENGINE_STATE_ORDER: TaskState[] = [
  'SUCCEEDED',
  'RUNNING',
  'READY',
  'FAILED_RETRYABLE',
  'PENDING',
  'DEAD',
  'UPSTREAM_FAILED',
  'CANCELLED',
];
