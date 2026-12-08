import type { RunTask } from '../../api/types';
import { DISPLAY_STATE_META, type DisplayState } from '../../domain/taskState';
import { backoffSecondsLeft } from '../../lease/lease';

/** One-line status under a task name: "Retrying in 8 s", "Running · attempt 2". */
export function nodeCaption(task: RunTask, display: DisplayState, now: number): string {
  if (display === 'retry') {
    const left = backoffSecondsLeft(task.availableAt, now);
    return left !== null ? `Retrying in ${left} s` : 'Retrying';
  }
  if (display === 'running' && task.attempt > 1) return `Running · attempt ${task.attempt}`;
  if (display === 'ready' && task.attempt >= 1) return `Ready · attempt ${task.attempt + 1}`;
  return DISPLAY_STATE_META[display].label;
}

const GROUP_WORDS: Record<DisplayState, string> = {
  running: 'running',
  retry: 'retrying',
  dead: 'dead',
  ready: 'ready',
  pending: 'pending',
  upstream: 'blocked',
  cancelled: 'cancelled',
  succeeded: 'done',
};

/** Order of the counts on a group: what is moving first, what is finished last. */
export const GROUP_COUNT_ORDER: readonly DisplayState[] = ['running', 'retry', 'dead', 'ready', 'pending', 'upstream', 'cancelled', 'succeeded'];

/** "37 running, 2 retrying, 80 done": every state with at least one child, in GROUP_COUNT_ORDER. */
export function groupCounts(counts: Partial<Record<DisplayState, number>>): { state: DisplayState; count: number; word: string }[] {
  return GROUP_COUNT_ORDER.filter((s) => (counts[s] ?? 0) > 0).map((s) => ({ state: s, count: counts[s] ?? 0, word: GROUP_WORDS[s] }));
}

export function groupCountsText(counts: Partial<Record<DisplayState, number>>): string {
  return groupCounts(counts)
    .map((c) => `${c.count} ${c.word}`)
    .join(', ');
}

/** Caption of a fan-out placeholder. */
export function placeholderCaption(status: 'waiting' | 'blocked' | 'empty', from: string, sourceState: string | undefined): string {
  if (status === 'empty') return '×0 · no items';
  if (status === 'blocked') return `Blocked · ${from} ${sourceState === 'CANCELLED' ? 'cancelled' : 'failed'}`;
  return `Fan-out · waits for ${from}`;
}

/** Caption of a pending join while its fan-outs' children are still out: "Waiting · 3 of 6 in". */
export function joinCaption(done: number, total: number): string {
  return `Waiting · ${done} of ${total} in`;
}
