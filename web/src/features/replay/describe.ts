import type { AttemptEnded, HistoryEntry } from '../../api/history';
import { runStateMeta } from '../../domain/taskState';
import type { Tx } from './timeline';

/** Speeds the player offers; 10x is the default. */
export const SPEEDS = [0.5, 1, 10, 50] as const;
export type Speed = (typeof SPEEDS)[number];
export const DEFAULT_SPEED: Speed = 10;
/** No gap between two transactions takes longer than this on screen. */
export const MAX_STEP_MS = 2000;

/**
 * Wall time to wait before showing the next transaction: the `ts` gap scaled by the speed,
 * capped at 2 s; a negative gap (ts is not monotonic along the order) counts as zero.
 */
export function playDelayMs(fromTs: string | null | undefined, toTs: string | null | undefined, speed: number): number {
  const a = fromTs ? Date.parse(fromTs) : NaN;
  const b = toTs ? Date.parse(toTs) : NaN;
  if (!Number.isFinite(a) || !Number.isFinite(b) || speed <= 0) return 0;
  return Math.min(MAX_STEP_MS, Math.max(0, (b - a) / speed));
}

export type KeyAction = 'prev' | 'next' | 'first' | 'last' | 'toggle' | 'prevTask' | 'nextTask';

/** The replay keyboard map: Left/Right, Home/End, Space, [ and ] (changes of the selected task). */
export function keyAction(key: string): KeyAction | null {
  switch (key) {
    case 'ArrowLeft':
      return 'prev';
    case 'ArrowRight':
      return 'next';
    case 'Home':
      return 'first';
    case 'End':
      return 'last';
    case ' ':
    case 'Spacebar':
      return 'toggle';
    case '[':
      return 'prevTask';
    case ']':
      return 'nextTask';
    default:
      return null;
  }
}

/**
 * `?replay=<tx>`: the position asked for, or null when none was given (open at the last one).
 * A value beyond the last transaction opens the last one; below 1 opens the first.
 */
export function parseReplayParam(value: string | null): number | null {
  if (value === null) return null;
  const trimmed = value.trim();
  if (!/^\d+$/.test(trimmed)) return null;
  const n = Number(trimmed);
  return Number.isSafeInteger(n) ? Math.max(1, n) : null;
}

export function clampPosition(p: number, last: number): number {
  if (last < 1) return 0;
  return Math.min(Math.max(1, Math.trunc(p)), last);
}

const stateWord = (state: string): string => state.charAt(0) + state.slice(1).toLowerCase().replace(/_/g, ' ');

/** "attempt 2 by worker-1 failed: HANDLER_ERROR", "released, not counted", "ended, reason not recorded". */
export function outcomeText(ended: AttemptEnded): string {
  const who = `Attempt ${String(ended.attempt)}${ended.workerId ? ` by ${ended.workerId}` : ''}`;
  switch (ended.outcome) {
    case 'SUCCEEDED':
      return `${who} succeeded`;
    case 'RELEASED':
      return `${who} released, not counted`;
    case 'RETRY':
      return `${who} failed${ended.failure ? `: ${ended.failure}` : ''}, retry scheduled`;
    case 'ENDED_UNRECORDED':
      return `${who} ended, reason not recorded`;
    case 'DEAD':
      return `${who} failed${ended.failure ? `: ${ended.failure}` : ''}, no attempts left`;
    case 'CANCELLED':
      return `${who} cancelled`;
  }
}

export function causeText(cause: string): string {
  switch (cause) {
    case 'REAPER':
      return 'by the reaper (lease ran out)';
    case 'CANCEL':
      return 'by a cancel';
    case 'REQUEUE':
      return 'by a requeue';
    case 'SWEEP':
      return 'by the sweep';
    default:
      return `cause ${cause.toLowerCase().replace(/_/g, ' ')}`;
  }
}

export function kindLabel(entry: HistoryEntry): string {
  switch (entry.kind) {
    case 'RUN_CREATED':
      return 'Run created';
    case 'RUN_STATE':
      return 'Run';
    case 'TASK_STATE':
      return 'Task';
    case 'FAN_OUT_EXPANDED':
      return 'Fan-out';
  }
}

/** One line for an entry, used by lists and the slider's value text. */
export function entrySummary(entry: HistoryEntry): string {
  switch (entry.kind) {
    case 'RUN_CREATED':
      return `run created with ${String(entry.data.tasks.length)} ${entry.data.tasks.length === 1 ? 'task' : 'tasks'}`;
    case 'RUN_STATE':
      return `run ${entry.data.state}`;
    case 'TASK_STATE':
      return `${entry.taskKey ?? entry.taskId ?? 'task'} ${entry.data.state}`;
    case 'FAN_OUT_EXPANDED':
      return `${entry.data.fanOut} expanded to ${String(entry.data.count)}`;
  }
}

/** "previousState -> state" in words, for tables. */
export function changeText(entry: HistoryEntry): string {
  switch (entry.kind) {
    case 'RUN_CREATED':
      return stateWord(entry.data.state);
    case 'RUN_STATE':
      return entry.data.previousState ? `${stateWord(entry.data.previousState)} → ${stateWord(entry.data.state)}` : stateWord(entry.data.state);
    case 'TASK_STATE':
      return entry.data.previousState ? `${stateWord(entry.data.previousState)} → ${stateWord(entry.data.state)}` : stateWord(entry.data.state);
    case 'FAN_OUT_EXPANDED':
      return `${String(entry.data.count)} ${entry.data.count === 1 ? 'child' : 'children'}`;
  }
}

/** The slider's aria-valuetext: "change 17 of 42, resize[0] RUNNING". */
export function positionText(p: number, last: number, tx: Tx | undefined): string {
  const head = `change ${String(p)} of ${String(last)}`;
  const first = tx?.entries.find((e) => e.kind === 'TASK_STATE') ?? tx?.entries[0];
  return first ? `${head}, ${entrySummary(first)}` : head;
}

/** The headline over the graph at a position: the most telling change of its transaction. */
export function describeTx(tx: Tx): { headline: string; body: string } {
  const tasks = tx.entries.filter((e): e is Extract<HistoryEntry, { kind: 'TASK_STATE' }> => e.kind === 'TASK_STATE');
  const runState = tx.entries.find((e) => e.kind === 'RUN_STATE');
  const created = tx.entries.find((e) => e.kind === 'RUN_CREATED');
  const expanded = tx.entries.find((e) => e.kind === 'FAN_OUT_EXPANDED');
  const more = (shown: number) => {
    const rest = tx.entries.length - shown;
    return rest > 0 ? `${String(rest)} more ${rest === 1 ? 'change' : 'changes'} in the same transaction.` : '';
  };
  if (created) {
    const ready = created.data.tasks.filter((t) => t.state === 'READY').length;
    const copied = created.data.tasks.filter((t) => t.copiedFromTaskId).length;
    return {
      headline: 'The run was created',
      body: `${String(ready)} ready to start${copied ? `, ${String(copied)} copied from the source run` : ''}.`,
    };
  }
  const failed = tasks.find((e) => e.data.attemptEnded && (e.data.attemptEnded.outcome === 'RETRY' || e.data.attemptEnded.outcome === 'DEAD'));
  if (failed?.data.attemptEnded) {
    const ended = failed.data.attemptEnded;
    const key = failed.taskKey ?? 'a task';
    return {
      headline: ended.outcome === 'DEAD' ? `${key} died on attempt ${String(ended.attempt)}` : `${key} failed attempt ${String(ended.attempt)}`,
      body: [outcomeText(ended) + '.', more(1)].filter(Boolean).join(' '),
    };
  }
  if (runState?.kind === 'RUN_STATE') {
    return { headline: `The run ${runStateMeta(runState.data.state).label.toLowerCase()}`, body: more(1) };
  }
  if (expanded?.kind === 'FAN_OUT_EXPANDED') {
    const source = tasks[0]?.taskKey;
    return {
      headline: `${expanded.data.fanOut} expanded to ${String(expanded.data.count)}`,
      body: source ? `${source} succeeded and its children were created together.` : 'The children were created together.',
    };
  }
  const first = tasks[0];
  if (first) {
    const key = first.taskKey ?? 'a task';
    const s = first.data.state;
    const headline =
      s === 'RUNNING'
        ? `${key} started${first.data.workerId ? ` on ${first.data.workerId}` : ''}`
        : s === 'SUCCEEDED'
          ? `${key} succeeded`
          : s === 'READY'
            ? `${key} became ready`
            : `${key}: ${stateWord(s).toLowerCase()}`;
    return { headline, body: more(1) };
  }
  return { headline: `Change ${String(tx.tx)}`, body: '' };
}

const pad = (n: number, w = 2) => String(n).padStart(w, '0');

/** 10:15:31.840 */
export function clockMs(ts: string | null | undefined): string {
  const d = ts ? new Date(ts) : null;
  if (!d || Number.isNaN(d.getTime())) return '—';
  return `${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}.${pad(d.getMilliseconds(), 3)}`;
}

/** "+1.72 s from run start" */
export function sinceStart(ts: string | null | undefined, start: string | null | undefined): string | null {
  const a = start ? Date.parse(start) : NaN;
  const b = ts ? Date.parse(ts) : NaN;
  if (!Number.isFinite(a) || !Number.isFinite(b)) return null;
  const s = (b - a) / 1000;
  const sign = s < 0 ? '−' : '+';
  const abs = Math.abs(s);
  const text = abs < 60 ? `${abs.toFixed(2)} s` : abs < 3600 ? `${Math.floor(abs / 60)} min ${pad(Math.floor(abs % 60))} s` : `${Math.floor(abs / 3600)} h ${pad(Math.floor((abs % 3600) / 60))} min`;
  return `${sign}${text} from run start`;
}
