/**
 * Which fan-out groups the user opened, per run, kept while the page is open (not stored):
 * leaving a run and coming back shows the groups as they were left.
 */
const opened = new Map<string, ReadonlySet<string>>();
const EMPTY: ReadonlySet<string> = new Set();

export function openedGroups(runId: string): ReadonlySet<string> {
  return opened.get(runId) ?? EMPTY;
}

export function toggleGroup(runId: string, fanOutKey: string): ReadonlySet<string> {
  const next = new Set(openedGroups(runId));
  if (next.has(fanOutKey)) next.delete(fanOutKey);
  else next.add(fanOutKey);
  opened.set(runId, next);
  return next;
}
