import type { WorkerEntry, WorkersSnapshot, WorkerState } from '../../api/workers';

/**
 * What the Workers view shows, as plain data. Ages are the age the API reported plus the time since the
 * read arrived, so a list that is not refreshed keeps ageing; the browser clock only supplies the difference.
 */

export interface WorkerRow extends WorkerEntry {
  /** Milliseconds since the last report, now; null when the API gave none. */
  ageMillis: number | null;
  /** Live and every slot is taken. */
  allSlotsBusy: boolean;
  /** The count of running tasks was given up (or the worker holds none the registry knows of). */
  runningUnknown: boolean;
}

export const STATE_ORDER: readonly WorkerState[] = ['live', 'unregistered', 'lost', 'ended'];

export function ageMillisOf(entry: WorkerEntry, receivedAt: number, now: number): number | null {
  if (entry.lastSeenAgoMillis === null) return null;
  return entry.lastSeenAgoMillis + Math.max(0, now - receivedAt);
}

export function toRow(entry: WorkerEntry, receivedAt: number, now: number): WorkerRow {
  return {
    ...entry,
    ageMillis: ageMillisOf(entry, receivedAt, now),
    allSlotsBusy: entry.state === 'live' && entry.concurrency !== null && entry.runningTasks !== null && entry.runningTasks >= entry.concurrency,
    runningUnknown: entry.state !== 'ended' && entry.runningTasks === null,
  };
}

/** Live first, then unregistered, lost and ended; by id, then start time inside a state. Does not change its input. */
export function sortWorkers<T extends WorkerEntry>(workers: readonly T[]): T[] {
  return [...workers].sort(
    (a, b) =>
      STATE_ORDER.indexOf(a.state) - STATE_ORDER.indexOf(b.state) ||
      a.workerId.localeCompare(b.workerId) ||
      (a.startedAt ?? '').localeCompare(b.startedAt ?? ''),
  );
}

export function workerRows(snapshot: WorkersSnapshot, now: number): WorkerRow[] {
  return sortWorkers(snapshot.workers.map((w) => toRow(w, snapshot.receivedAt, now)));
}

export interface WorkerCounts {
  total: number;
  byState: Record<WorkerState, number>;
  /** Live workers by kind (`java` for those without a label). */
  liveByKind: Record<string, number>;
  /** Slots of live workers, and those known to be taken. */
  slots: number;
  busySlots: number;
  /** Live workers whose running count is unknown: busy slots are then a lower bound. */
  unknownRunning: number;
  duplicates: number;
}

export function countWorkers(workers: readonly WorkerEntry[]): WorkerCounts {
  const counts: WorkerCounts = {
    total: workers.length,
    byState: { live: 0, lost: 0, ended: 0, unregistered: 0 },
    liveByKind: {},
    slots: 0,
    busySlots: 0,
    unknownRunning: 0,
    duplicates: 0,
  };
  for (const w of workers) {
    counts.byState[w.state] += 1;
    if (w.duplicateId) counts.duplicates += 1;
    if (w.state !== 'live') continue;
    const kind = w.kind ?? (w.connection === 'database' ? 'java' : 'other');
    counts.liveByKind[kind] = (counts.liveByKind[kind] ?? 0) + 1;
    counts.slots += w.concurrency ?? 0;
    if (w.runningTasks === null) counts.unknownRunning += 1;
    else counts.busySlots += w.runningTasks;
  }
  return counts;
}

export interface WorkerGroup {
  state: WorkerState;
  rows: WorkerRow[];
}

/** The non-empty states in display order. */
export function groupByState(rows: readonly WorkerRow[]): WorkerGroup[] {
  return STATE_ORDER.map((state) => ({ state, rows: rows.filter((r) => r.state === state) })).filter((g) => g.rows.length > 0);
}

/** What the page renders. `truncated` and `stale` ride on the states that have a list. */
export type WorkersScreen =
  | { kind: 'loading' }
  | { kind: 'unsupported' }
  | { kind: 'failed' }
  | { kind: 'empty'; truncated: boolean; stale: StaleInfo | null }
  | { kind: 'lost-only'; groups: WorkerGroup[]; counts: WorkerCounts; truncated: boolean; stale: StaleInfo | null }
  | { kind: 'list'; groups: WorkerGroup[]; counts: WorkerCounts; truncated: boolean; stale: StaleInfo | null };

/** The last read failed and an older one is kept: how old it is. */
export interface StaleInfo {
  ageMillis: number;
}

export interface WorkersInput {
  /** `undefined`: nothing read yet; `null`: the API has no /workers. */
  data: WorkersSnapshot | null | undefined;
  /** The latest read failed. */
  failed: boolean;
}

export function workersScreen(input: WorkersInput, now: number): WorkersScreen {
  const { data, failed } = input;
  if (data === null) return { kind: 'unsupported' };
  if (data === undefined) return failed ? { kind: 'failed' } : { kind: 'loading' };
  const stale: StaleInfo | null = failed ? { ageMillis: Math.max(0, now - data.receivedAt) } : null;
  const rows = workerRows(data, now);
  if (rows.length === 0) return { kind: 'empty', truncated: data.truncated, stale };
  const counts = countWorkers(data.workers);
  const groups = groupByState(rows);
  const onlyLost = rows.every((r) => r.state === 'lost' || r.state === 'ended');
  // "Only lost workers": nothing live or unregistered is there; ended ones leave quietly.
  const lostOnly = onlyLost && counts.byState.lost > 0;
  return { kind: lostOnly ? 'lost-only' : 'list', groups, counts, truncated: data.truncated, stale };
}
