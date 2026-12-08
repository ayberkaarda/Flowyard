import type { RunDetail } from '../../api/types';
import { isTerminalRunState } from '../../domain/taskState';
import type { ChaosInjected, ChaosKind, RunStateChanged, TaskLeaseRenewed, TaskStateChanged } from '../../events/eventTypes';

/**
 * What the dashboard remembers about chaos: every injection, with the tasks the target held at that
 * moment, and the run events that followed it. The timeline is derived from this list alone, so it
 * reads the same whether the injection came from this tab or from the stream.
 */

/** A task the target was running when the chaos started, frozen at that moment. */
export interface HeldTask {
  runId: string;
  taskId: string;
  taskKey: string;
  workerId: string | null;
  attempt: number;
  leaseUntil: string | null;
  lastHeartbeat: string | null;
}

export interface ChaosEntry {
  type: 'chaos';
  id: string;
  /** The API's id for the action (202 body and stream event), when known. */
  eventId: string | null;
  kind: ChaosKind;
  target: string | null;
  seconds: number | null;
  ts: string;
  /** `local`: recorded when this tab sent the request; replaced by the stream's own timestamp when it arrives. */
  source: 'local' | 'stream';
  held: HeldTask[];
  /** Runs this injection can affect: the ones it was started from or that had work in flight. */
  runIds: string[];
}

export type JournalEntry =
  | ChaosEntry
  | { type: 'task'; event: TaskStateChanged }
  | { type: 'lease'; event: TaskLeaseRenewed }
  | { type: 'run'; event: RunStateChanged };

export type Journal = readonly JournalEntry[];

export const EMPTY_JOURNAL: Journal = [];

/** Stream and local copies of one injection are merged when they are this close. */
const SAME_INJECTION_MS = 15_000;
/** Run events are kept only while an injection is this recent. */
const WATCH_MS = 10 * 60_000;
const MAX_ENTRIES = 2000;

const time = (iso: string | null | undefined): number => {
  if (!iso) return Number.NaN;
  return Date.parse(iso);
};

/** Tasks the injection hits, read from every run the cache holds. */
export function heldTasks(runs: readonly RunDetail[], kind: ChaosKind, target: string | null): HeldTask[] {
  const out: HeldTask[] = [];
  for (const run of runs) {
    for (const t of run.tasks) {
      if (t.state !== 'RUNNING') continue;
      if (kind === 'worker.kill' && (!target || t.workerId !== target)) continue;
      out.push({
        runId: run.id,
        taskId: t.id,
        taskKey: t.key,
        workerId: t.workerId,
        attempt: t.attempt,
        leaseUntil: t.leaseUntil,
        lastHeartbeat: t.leaseRenewedAt ?? t.startedAt,
      });
    }
  }
  return out;
}

function affectedRuns(runs: readonly RunDetail[], held: readonly HeldTask[], kind: ChaosKind, extra: readonly string[]): string[] {
  const ids = new Set<string>(extra);
  for (const h of held) ids.add(h.runId);
  // A stall reaches every run with work in flight, not only the ones with a running task.
  if (kind === 'database.stall') for (const r of runs) if (!isTerminalRunState(r.state)) ids.add(r.id);
  return [...ids];
}

function trim(journal: JournalEntry[]): Journal {
  return journal.length > MAX_ENTRIES ? journal.slice(journal.length - MAX_ENTRIES) : journal;
}

interface InjectionInput {
  kind: ChaosKind;
  target: string | null;
  seconds: number | null;
  ts: string;
  source: 'local' | 'stream';
  eventId?: string | null;
  /** Run detail snapshots from the cache at the moment of the injection. */
  runs: readonly RunDetail[];
  /** The run page the action was started from, if any. */
  runId?: string | null;
}

/**
 * Adds one injection. The tab that sends a chaos request records it at once; when the stream reports the
 * same action, the two become one entry carrying the server's timestamp.
 */
export function recordInjection(journal: Journal, input: InjectionInput): Journal {
  const held = heldTasks(input.runs, input.kind, input.target);
  const at = time(input.ts);
  const eventId = input.eventId ?? null;
  const twinIndex = journal.findIndex(
    (e) =>
      e.type === 'chaos' &&
      (eventId !== null && e.eventId !== null
        ? e.eventId === eventId
        : e.kind === input.kind && e.target === input.target && e.source !== input.source && Math.abs(time(e.ts) - at) <= SAME_INJECTION_MS),
  );
  const twin = journal[twinIndex];
  if (twin?.type === 'chaos') {
    const merged: ChaosEntry = {
      ...twin,
      eventId: twin.eventId ?? eventId,
      // The server's clock wins; the local copy keeps the snapshot it took first.
      ts: input.source === 'stream' ? input.ts : twin.ts,
      source: twin.source === 'stream' || input.source === 'stream' ? 'stream' : 'local',
      seconds: twin.seconds ?? input.seconds,
      held: twin.held.length > 0 ? twin.held : held,
      runIds: [...new Set([...twin.runIds, ...affectedRuns(input.runs, held, input.kind, input.runId ? [input.runId] : [])])],
    };
    const next = journal.slice();
    next[twinIndex] = merged;
    return next;
  }
  const entry: ChaosEntry = {
    type: 'chaos',
    id: eventId ? `chaos-${eventId}` : `${input.kind}:${input.target ?? ''}:${input.ts}`,
    eventId,
    kind: input.kind,
    target: input.target,
    seconds: input.seconds,
    ts: input.ts,
    source: input.source,
    held,
    runIds: affectedRuns(input.runs, held, input.kind, input.runId ? [input.runId] : []),
  };
  return trim([...journal, entry]);
}

export function recordStreamInjection(journal: Journal, event: ChaosInjected, runs: readonly RunDetail[]): Journal {
  return recordInjection(journal, { ...event, source: 'stream', eventId: event.id, runs });
}

/** True while a recent injection makes run events worth keeping. */
export function isWatching(journal: Journal, now: number): boolean {
  for (let i = journal.length - 1; i >= 0; i--) {
    const e = journal[i];
    if (e?.type === 'chaos') return now - time(e.ts) <= WATCH_MS;
  }
  return false;
}

/** Keeps a run event when an injection is being watched; otherwise the journal is returned unchanged. */
export function recordRunEvent(
  journal: Journal,
  event: TaskStateChanged | TaskLeaseRenewed | RunStateChanged,
  now: number,
): Journal {
  if (!isWatching(journal, now)) return journal;
  const entry: JournalEntry =
    event.type === 'task.state_changed'
      ? { type: 'task', event }
      : event.type === 'task.lease_renewed'
        ? { type: 'lease', event }
        : { type: 'run', event };
  return trim([...journal, entry]);
}
