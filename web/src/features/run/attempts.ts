import type { AttemptSummary } from '../../api/types';
import type { DisplayState } from '../../domain/taskState';

export interface OutcomeView {
  display: DisplayState;
  label: string;
}

/**
 * Turns an attempt's recorded outcome into a chip. Outcome words come from the task log, so
 * this matches loosely; the newest attempt of a live task falls back to the task's own state.
 */
export function outcomeView(attempt: AttemptSummary, isLatest: boolean, taskState: string, maxAttempts: number): OutcomeView | null {
  const o = (attempt.outcome ?? '').toUpperCase();
  const reason = (attempt.reason ?? '').toUpperCase();
  if (o.includes('SUCCEED') || o === 'OK' || o === 'COMPLETED') return { display: 'succeeded', label: 'Succeeded' };
  if (o === 'RUNNING' && isLatest && taskState === 'RUNNING') return { display: 'running', label: 'Running' };
  if (reason.includes('LEASE') || o.includes('RECLAIM') || o.includes('EXPIRE')) {
    return o.includes('DEAD') ? { display: 'dead', label: 'Lease lost, out of attempts' } : { display: 'ready', label: 'Reclaimed' };
  }
  if (reason.includes('TIMEOUT') && !o.includes('DEAD')) return { display: 'retry', label: 'Timed out, retried' };
  if (o.includes('DEAD') || o.includes('EXHAUST') || (o.includes('FAIL') && isLatest && taskState === 'DEAD')) {
    return { display: 'dead', label: attempt.attempt >= maxAttempts ? 'Failed, out of attempts' : 'Failed' };
  }
  if (o.includes('FAIL') || o.includes('RETR') || o.includes('TIMEOUT') || o.includes('ERROR')) {
    return { display: 'retry', label: 'Failed, retried' };
  }
  if (isLatest) {
    if (taskState === 'RUNNING') return { display: 'running', label: 'Running' };
    if (taskState === 'SUCCEEDED') return { display: 'succeeded', label: 'Succeeded' };
    if (taskState === 'DEAD') return { display: 'dead', label: 'Failed, out of attempts' };
  }
  return null;
}

/** "ran 0.31 s" style span between the first and last log line of an attempt. */
export function attemptSpanMs(attempt: AttemptSummary): number | null {
  if (!attempt.firstTs || !attempt.lastTs) return null;
  const ms = Date.parse(attempt.lastTs) - Date.parse(attempt.firstTs);
  return Number.isFinite(ms) && ms >= 0 ? ms : null;
}

export function seconds(ms: number): string {
  return ms < 10_000 ? `${(ms / 1000).toFixed(2)} s` : `${Math.round(ms / 1000)} s`;
}
