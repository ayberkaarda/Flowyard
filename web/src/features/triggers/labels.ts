import type { Firing, FiringSource, Trigger } from '../../api/triggers';

export const SOURCE_LABEL: Record<FiringSource, string> = {
  SCHEDULE: 'Schedule',
  CATCH_UP: 'Catch-up',
  MANUAL: 'Manual',
  WEBHOOK: 'Webhook',
};

/** "3 missed", "10,000 or more"; null for a row that stands for one slot. */
export function missedText(f: Pick<Firing, 'missedCount' | 'missedCountCapped'>): string | null {
  if (f.missedCount === null) return null;
  const n = f.missedCount.toLocaleString('en-US');
  return f.missedCountCapped ? `${n} or more` : `${n} missed`;
}

export function workflowTarget(t: Trigger): string {
  return t.workflow.version === null ? 'latest version' : `pinned to v${t.workflow.version}`;
}
