import { WORKERS_POLL_MS, type WorkerEntry, type WorkersSnapshot, type WorkerState } from '../../api/workers';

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
  /** Gone itself, and its id is counted with another process: a live one, or one that started later. */
  countedWith: 'live' | 'newer' | null;
  /** Live and every slot is taken. */
  full: boolean;
  /** How many handlers another live worker has and this live one does not, and the names of the first few. */
  lackCount: number;
  lacks: string[];
  /** Names the API left out of `handlers`. */
  handlersCut: number;
}

/** The reader asks which worker is missing, so lost comes first. Live rows with a warning go before the others. */
export const STATE_ORDER: readonly WorkerState[] = ['lost', 'unregistered', 'live', 'ended'];

const collator = new Intl.Collator(undefined, { numeric: true });

/** go-2 before go-10. */
export const compareNames = (a: string, b: string): number => collator.compare(a, b);

function warningRank(row: WorkerRow): number {
  if (row.state !== 'live') return 0;
  if (row.duplicateId) return 0;
  return row.lackCount > 0 ? 1 : 2;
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

/**
 * The process of each id without a live one that started last. A worker that crashes again and again under one id
 * leaves a row per process, but it is one worker with the slots of one.
 */
function lastGone(workers: readonly WorkerEntry[], live: ReadonlyMap<string, LiveId>, state: 'lost' | 'ended' | null): Map<string, WorkerEntry> {
  const last = new Map<string, WorkerEntry>();
  for (const w of workers) {
    if (w.state !== 'lost' && w.state !== 'ended') continue;
    if ((state !== null && w.state !== state) || live.has(w.workerId)) continue;
    const other = last.get(w.workerId);
    if (!other || (Date.parse(w.startedAt ?? '') || 0) > (Date.parse(other.startedAt ?? '') || 0)) last.set(w.workerId, w);
  }
  return last;
}

export interface WorkerCounts {
  total: number;
  /** Rows, one per process. */
  byState: Record<WorkerState, number>;
  /** Worker ids with a lost process and no live one, and those whose processes all ended. */
  lostWorkers: number;
  endedWorkers: number;
  /** Slots of live workers, and those taken. Never more taken than there are, although a count can run ahead. */
  slots: number;
  busySlots: number;
  /** Running tasks were not counted. Unregistered workers, which only their tasks reveal, are then missing too. */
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
    lostWorkers: 0,
    endedWorkers: 0,
    slots: 0,
    busySlots: 0,
    loadUnknown: workers.some((w) => w.runningTasks === null),
    lostSlots: 0,
    unregisteredTasks: 0,
    full: 0,
  };
  for (const w of workers) {
    counts.byState[w.state] += 1;
    if (w.state === 'unregistered') counts.unregisteredTasks += w.runningTasks ?? 0;
  }
  const live = liveIds(workers);
  const lost = lastGone(workers, live, 'lost');
  counts.lostWorkers = lost.size;
  counts.endedWorkers = [...lastGone(workers, live, 'ended').keys()].filter((id) => !lost.has(id)).length;
  for (const w of lost.values()) counts.lostSlots += w.concurrency ?? 0;
  // Running tasks carry a worker id, not a process: two rows with one id show the same number.
  for (const id of live.values()) {
    counts.slots += id.slots;
    if (id.running === null) continue;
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
  /** Live processes that name it, that do not have it, and whose cut list does not name it. */
  have: number;
  missing: number;
  unsure: number;
  /** The ids of those that do not have it, while they are few enough to be named. */
  missingOn: string[];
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

/** Up to this many workers without a handler are named. */
export const MAX_NAMED = 2;
/** Up to this many missing handlers of one worker are named. */
const MAX_LACKS = 10;

const COVERAGE_ORDER: readonly CoverageStatus[] = ['none', 'some', 'unsure', 'all', 'idle'];

export const handlersCutOf = (w: WorkerEntry): number => Math.max(0, w.handlerCount - w.handlers.length);

/** True when this live worker is known not to have the handler. A cut list proves nothing about a name it leaves out. */
export function lacksHandler(w: WorkerEntry, name: string): boolean {
  return w.state === 'live' && handlersCutOf(w) === 0 && !w.handlers.includes(name);
}

function coverageStatus(live: number, have: number, missing: number): CoverageStatus {
  if (live === 0) return 'idle';
  if (missing > 0) return have === 0 ? 'none' : 'some';
  return have < live ? 'unsure' : 'all';
}

/**
 * Counts who has what in one pass over the lists. Never asks each worker about each name: one credential may register
 * a hundred workers with names of their own, and five thousand names times five hundred workers would stop the page.
 */
export function handlerCoverage(workers: readonly WorkerEntry[]): Handlers {
  const live = workers.filter((w) => w.state === 'live');
  /** Live workers with a full list: the only ones that can lack a handler. */
  const full = live.filter((w) => handlersCutOf(w) === 0).map((w) => ({ workerId: w.workerId, has: new Set(w.handlers) }));
  const counted = new Map<string, { have: number; haveFull: number }>();
  for (const w of workers) {
    const isLive = w.state === 'live';
    const isFull = isLive && handlersCutOf(w) === 0;
    for (const name of new Set(w.handlers)) {
      let n = counted.get(name);
      if (!n) counted.set(name, (n = { have: 0, haveFull: 0 }));
      if (isLive) n.have += 1;
      if (isFull) n.haveFull += 1;
    }
  }
  const byStatus = new Map<CoverageStatus, HandlerCoverage[]>(COVERAGE_ORDER.map((status) => [status, []]));
  for (const [name, { have, haveFull }] of counted) {
    const missing = full.length - haveFull;
    const status = coverageStatus(live.length, have, missing);
    // Few names are missing on one or two workers only when many lists hold them, so this stays short too.
    const missingOn = missing > 0 && missing <= MAX_NAMED ? full.filter((w) => !w.has.has(name)).map((w) => w.workerId) : [];
    byStatus.get(status)?.push({ name, status, have, missing, unsure: live.length - have - missing, missingOn: missingOn.sort(compareNames) });
  }
  const items = COVERAGE_ORDER.flatMap((status) => (byStatus.get(status) ?? []).sort((a, b) => compareNames(a.name, b.name)));
  return {
    live: live.length,
    items,
    covered: byStatus.get('all')?.length ?? 0,
    gaps: (byStatus.get('none')?.length ?? 0) + (byStatus.get('some')?.length ?? 0),
    // Every name is among the counted ones: who has fewer than all of them lacks one.
    lacking: full.filter((w) => w.has.size < counted.size).length,
    cut: Math.max(0, ...live.map(handlersCutOf)),
  };
}

/** Which of the `uneven` handlers a live worker lacks: how many, and the first few by name. */
function lacksOf(w: WorkerEntry, uneven: readonly string[], isUneven: ReadonlySet<string>): { lackCount: number; lacks: string[] } {
  if (w.state !== 'live' || handlersCutOf(w) > 0) return { lackCount: 0, lacks: [] };
  const has = new Set(w.handlers);
  const lackCount = uneven.length - [...has].filter((name) => isUneven.has(name)).length;
  const lacks: string[] = [];
  for (const name of uneven) {
    if (lacks.length === Math.min(lackCount, MAX_LACKS)) break;
    if (!has.has(name)) lacks.push(name);
  }
  return { lackCount, lacks };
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
  const isUneven = new Set(uneven);
  const last = lastGone(workers, ids, null);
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
      countedWith: w.state !== 'lost' && w.state !== 'ended' ? null : id !== undefined ? 'live' : last.get(w.workerId) === w ? null : 'newer',
      full: w.state === 'live' && id !== undefined && isFull(id),
      ...lacksOf(w, uneven, isUneven),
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
  | { kind: 'empty' | 'list'; view: WorkersView };

export interface WorkersInput {
  /** `undefined`: nothing read yet; `null`: the API has no /workers. */
  data: WorkersSnapshot | null | undefined;
  /** The latest read failed. */
  failed: boolean;
}

/** Three polls without a new answer, for whatever reason: a read that hangs, a tab that slept, a browser offline. */
export const OLD_AFTER_MS = 3 * WORKERS_POLL_MS;

/** The read on screen no longer speaks for now. */
export const isOld = (failed: boolean, elapsed: number): boolean => failed || elapsed > OLD_AFTER_MS;

export function workersScreen({ data, failed }: WorkersInput): WorkersScreen {
  if (data === null) return { kind: 'unsupported' };
  if (data === undefined) return failed ? { kind: 'failed' } : { kind: 'loading' };
  const view = workersView(data);
  return { kind: view.rows.length === 0 ? 'empty' : 'list', view };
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

/** Lost only when no live process has the id. */
function lostIds(view: WorkersView): Set<string> {
  return new Set(view.rows.filter((r) => r.state === 'lost' && r.countedWith !== 'live').map((r) => r.workerId));
}

/**
 * What changed between two reads that is worth saying, or null. Never for an ordinary read, and never that nothing can
 * run: an older worker that does not report itself is in the list only while it holds a task.
 */
export function announcement(before: WorkersView, after: WorkersView): string | null {
  const said: string[] = [];
  const wasLost = lostIds(before);
  const isLost = lostIds(after);
  const lost = [...isLost].filter((id) => !wasLost.has(id));
  const live = new Set(after.rows.filter((r) => r.state === 'live').map((r) => r.workerId));
  const back = [...wasLost].filter((id) => live.has(id));
  if (lost.length > 0) said.push(lost.length === 1 ? `${lost[0] ?? ''} is lost.` : `${String(lost.length)} workers are lost.`);
  if (back.length > 0) said.push(back.length === 1 ? `${back[0] ?? ''} is live again.` : `${String(back.length)} workers are live again.`);
  return said.length > 0 ? said.join(' ') : null;
}
