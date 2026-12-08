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
