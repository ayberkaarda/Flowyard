import type { WorkerEntry, WorkersSnapshot, WorkerState } from '../../api/workers';

/**
 * What the Workers view shows, as plain data. Everything here belongs to one read; times are given as they
 * were at that read, and the page adds the time since. So a list that is not refreshed keeps ageing, and the
 * browser clock only supplies the difference.
 */

export interface WorkerRow extends WorkerEntry {
  /** Stable between reads, and different for two processes that share an id. */
  key: string;
  /** How long the process had been up, and how long ago it stopped, at the read. */
  upMillis: number | null;
  endedAgoMillis: number | null;
  /** Live processes with this id. Above 1 they share `runningTasks`, which counts by id. */
  processes: number;
  /** Not live itself while a live process has its id: the tasks may be that one's. */
  sharesTasks: boolean;
  /** Live and every slot is taken. */
  full: boolean;
  /** Handlers another live worker has and this live one does not. */
  lacks: string[];
  /** Names the API left out of `handlers`. */
  handlersCut: number;
}

/** The reader asks which worker is missing, so lost comes first. Live rows with a warning go before the others. */
export const STATE_ORDER: readonly WorkerState[] = ['lost', 'unregistered', 'live', 'ended'];

/** go-2 before go-10. */
export function compareNames(a: string, b: string): number {
  return a.localeCompare(b, undefined, { numeric: true });
}

function warningRank(row: WorkerRow): number {
  if (row.state !== 'live') return 0;
  if (row.duplicateId) return 0;
  return row.lacks.length > 0 ? 1 : 2;
}

const lastIfNull = (n: number | null) => n ?? Number.MAX_SAFE_INTEGER;

/** Lost (latest heard first), unregistered, live with a warning, live, ended (latest first). Never by load. */
export function sortRows(rows: readonly WorkerRow[]): WorkerRow[] {
  return [...rows].sort(
    (a, b) =>
      STATE_ORDER.indexOf(a.state) - STATE_ORDER.indexOf(b.state) ||
      (a.state === 'lost' ? lastIfNull(a.lastSeenAgoMillis) - lastIfNull(b.lastSeenAgoMillis) : 0) ||
      (a.state === 'ended' ? lastIfNull(a.endedAgoMillis) - lastIfNull(b.endedAgoMillis) : 0) ||
      warningRank(a) - warningRank(b) ||
      compareNames(a.workerId, b.workerId) ||
      (a.startedAt ?? '').localeCompare(b.startedAt ?? ''),
  );
}

/** One id of live workers: its processes share the count of running tasks. */
interface LiveId {
  processes: number;
  slots: number;
  running: number | null;
}

function liveIds(workers: readonly WorkerEntry[]): Map<string, LiveId> {
  const ids = new Map<string, LiveId>();
  for (const w of workers) {
    if (w.state !== 'live') continue;
    const id = ids.get(w.workerId) ?? { processes: 0, slots: 0, running: w.runningTasks };
    id.processes += 1;
    id.slots += w.concurrency ?? 0;
    ids.set(w.workerId, id);
  }
  return ids;
}

export interface WorkerCounts {
  total: number;
  byState: Record<WorkerState, number>;
  /** Slots of live workers, and those taken. Never more taken than there are, although a count can run ahead. */
  slots: number;
  busySlots: number;
  /** Some live worker's running tasks were not counted. */
  loadUnknown: boolean;
  /** Slots that went with the lost workers. */
  lostSlots: number;
  unregisteredTasks: number;
  full: number;
}

export function countWorkers(workers: readonly WorkerEntry[]): WorkerCounts {
  const counts: WorkerCounts = {
    total: workers.length,
    byState: { live: 0, lost: 0, ended: 0, unregistered: 0 },
    slots: 0,
    busySlots: 0,
    loadUnknown: false,
    lostSlots: 0,
    unregisteredTasks: 0,
    full: 0,
  };
  for (const w of workers) {
    counts.byState[w.state] += 1;
    if (w.state === 'lost') counts.lostSlots += w.concurrency ?? 0;
    if (w.state === 'unregistered') counts.unregisteredTasks += w.runningTasks ?? 0;
  }
  // Running tasks carry a worker id, not a process: two rows with one id show the same number.
  for (const id of liveIds(workers).values()) {
    counts.slots += id.slots;
    if (id.running === null) {
      counts.loadUnknown = true;
      continue;
    }
    counts.busySlots += Math.min(id.slots, id.running);
    if (isFull(id)) counts.full += id.processes;
  }
  return counts;
}

function isFull(id: LiveId): boolean {
  return id.running !== null && id.slots > 0 && id.running >= id.slots;
}

/**
 * Where a handler stands among the live workers. A claim does not look at the handler, so it is covered only when
 * every live worker has it. `none`: no live worker names it. `unsure`: no worker is known to lack it, but a list the
 * API cut does not name it. `idle`: nobody is live.
 */
export type CoverageStatus = 'none' | 'some' | 'unsure' | 'all' | 'idle';

export interface HandlerCoverage {
  name: string;
  status: CoverageStatus;
  /** Live processes that name it. */
  have: number;
  /** The ids of live processes that do not have it, one per process. */
  missingOn: string[];
  /** Live processes whose cut list does not name it. */
  unsure: number;
}

export interface Handlers {
  live: number;
  /** On no live worker, on some, not certain, on all; by name inside each. */
  items: HandlerCoverage[];
  covered: number;
  /** Not on every live worker. */
  gaps: number;
  /** Live workers that lack at least one. */
  lacking: number;
  /** The most names the API left out for one live worker. */
  cut: number;
}

const COVERAGE_ORDER: readonly CoverageStatus[] = ['none', 'some', 'unsure', 'all', 'idle'];

export const handlersCutOf = (w: WorkerEntry): number => Math.max(0, w.handlerCount - w.handlers.length);

/** True when this live worker is known not to have the handler. A cut list proves nothing about a name it leaves out. */
export function lacksHandler(w: WorkerEntry, name: string): boolean {
  return w.state === 'live' && handlersCutOf(w) === 0 && !w.handlers.includes(name);
}

export function handlerCoverage(workers: readonly WorkerEntry[]): Handlers {
  const live = workers.filter((w) => w.state === 'live');
  const names = new Set(workers.flatMap((w) => w.handlers));
  const lacking = new Set<WorkerEntry>();
  const items = [...names].map((name): HandlerCoverage => {
    const have = live.filter((w) => w.handlers.includes(name)).length;
    const missing = live.filter((w) => lacksHandler(w, name));
    for (const w of missing) lacking.add(w);
    const unsure = live.length - have - missing.length;
    let status: CoverageStatus = 'all';
    if (live.length === 0) status = 'idle';
    else if (have === 0 && missing.length > 0) status = 'none';
    else if (missing.length > 0) status = 'some';
    else if (unsure > 0) status = 'unsure';
    return { name, status, have, missingOn: missing.map((w) => w.workerId).sort(compareNames), unsure };
  });
  items.sort((a, b) => COVERAGE_ORDER.indexOf(a.status) - COVERAGE_ORDER.indexOf(b.status) || compareNames(a.name, b.name));
  return {
    live: live.length,
    items,
    covered: items.filter((h) => h.status === 'all').length,
    gaps: items.filter((h) => h.status === 'none' || h.status === 'some').length,
    lacking: lacking.size,
    cut: Math.max(0, ...live.map(handlersCutOf)),
  };
}

/** Everything the page draws from one read. */
export interface WorkersView {
  rows: WorkerRow[];
  counts: WorkerCounts;
  handlers: Handlers;
  truncated: boolean;
}

/** Milliseconds from `time` to the moment of the read, both on the server's clock when it sent one. */
function millisBefore(time: string | null, snapshot: WorkersSnapshot): number | null {
  if (time === null) return null;
  const read = snapshot.sampledAt === null ? snapshot.receivedAt : Date.parse(snapshot.sampledAt);
  const millis = read - Date.parse(time);
  return Number.isFinite(millis) ? Math.max(0, millis) : null;
}

export function workersView(snapshot: WorkersSnapshot): WorkersView {
  const { workers } = snapshot;
  const ids = liveIds(workers);
  const handlers = handlerCoverage(workers);
  // A handler no live worker has says nothing about one of them: the handlers card tells that story.
  const uneven = handlers.items.filter((h) => h.status === 'some').map((h) => h.name);
  const seen = new Map<string, number>();
  const rows = workers.map((w): WorkerRow => {
    const id = ids.get(w.workerId);
    const base = `${w.workerId} ${w.startedAt ?? ''}`;
    const nth = seen.get(base) ?? 0;
    seen.set(base, nth + 1);
    return {
      ...w,
      key: `${base} ${String(nth)}`,
      upMillis: millisBefore(w.startedAt, snapshot),
      endedAgoMillis: millisBefore(w.endedAt, snapshot),
      // The API says which ids are shared; a cut list can hold only one of the rows.
      processes: w.state !== 'live' ? 0 : w.duplicateId ? Math.max(2, id?.processes ?? 0) : 1,
      sharesTasks: w.state !== 'live' && id !== undefined,
      full: w.state === 'live' && id !== undefined && isFull(id),
      lacks: w.state === 'live' ? uneven.filter((name) => lacksHandler(w, name)) : [],
      handlersCut: handlersCutOf(w),
    };
  });
  return { rows: sortRows(rows), counts: countWorkers(workers), handlers, truncated: snapshot.truncated };
}

/** What the page renders. */
export type WorkersScreen =
  | { kind: 'loading' }
  | { kind: 'unsupported' }
  | { kind: 'failed' }
  | { kind: 'empty' | 'list'; view: WorkersView; stale: boolean };

export interface WorkersInput {
  /** `undefined`: nothing read yet; `null`: the API has no /workers. */
  data: WorkersSnapshot | null | undefined;
  /** The latest read failed. */
  failed: boolean;
}

export function workersScreen({ data, failed }: WorkersInput): WorkersScreen {
  if (data === null) return { kind: 'unsupported' };
  if (data === undefined) return failed ? { kind: 'failed' } : { kind: 'loading' };
  const view = workersView(data);
  return { kind: view.rows.length === 0 ? 'empty' : 'list', view, stale: failed };
}

/* ---------- Filters ---------- */

export type WorkerFilter = 'all' | 'live' | 'full' | 'lost' | 'unregistered' | 'ended';

export interface FilterOption {
  id: WorkerFilter;
  label: string;
  count: number;
}

/** All and Live always; the others while they match something or are the one selected. */
export function filterOptions(counts: WorkerCounts, selected: WorkerFilter): FilterOption[] {
  const all: FilterOption[] = [
    { id: 'all', label: 'All', count: counts.total },
    { id: 'live', label: 'Live', count: counts.byState.live },
    { id: 'full', label: 'Full', count: counts.full },
    { id: 'lost', label: 'Lost', count: counts.byState.lost },
    { id: 'unregistered', label: 'Unregistered', count: counts.byState.unregistered },
    { id: 'ended', label: 'Ended', count: counts.byState.ended },
  ];
  return all.filter((f) => f.id === 'all' || f.id === 'live' || f.count > 0 || f.id === selected);
}

export interface RowQuery {
  filter: WorkerFilter;
  /** Part of a worker id, in any case. */
  search: string;
  /** Only live workers that lack this handler. */
  without: string | null;
}

export function filterRows(rows: readonly WorkerRow[], { filter, search, without }: RowQuery): WorkerRow[] {
  const needle = search.trim().toLowerCase();
  return rows.filter(
    (r) =>
      (filter === 'all' || (filter === 'full' ? r.full : r.state === filter)) &&
      (needle === '' || r.workerId.toLowerCase().includes(needle)) &&
      (without === null || lacksHandler(r, without)),
  );
}

/* ---------- What a screen reader hears ---------- */

const canRun = (view: WorkersView) => view.counts.byState.live + view.counts.byState.unregistered > 0;

/** Lost only when no live process has the id. */
function lostIds(view: WorkersView): Set<string> {
  return new Set(view.rows.filter((r) => r.state === 'lost' && !r.sharesTasks).map((r) => r.workerId));
}

/** What changed between two reads that is worth saying, or null. Never for an ordinary read. */
export function announcement(before: WorkersView, after: WorkersView): string | null {
  const said: string[] = [];
  const wasLost = lostIds(before);
  const isLost = lostIds(after);
  const lost = [...isLost].filter((id) => !wasLost.has(id));
  const live = new Set(after.rows.filter((r) => r.state === 'live').map((r) => r.workerId));
  const back = [...wasLost].filter((id) => live.has(id));
  if (lost.length > 0) said.push(lost.length === 1 ? `${lost[0] ?? ''} is lost.` : `${String(lost.length)} workers are lost.`);
  if (back.length > 0) said.push(back.length === 1 ? `${back[0] ?? ''} is live again.` : `${String(back.length)} workers are live again.`);
  if (canRun(before) && !canRun(after)) said.push('Nothing can run your tasks.');
  return said.length > 0 ? said.join(' ') : null;
}
