import type { RunDetail } from '../../api/types';
import { clock } from '../../domain/format';
import { isTerminalRunState } from '../../domain/taskState';
import type { TaskStateChanged } from '../../events/eventTypes';
import type { ChaosEntry, HeldTask, Journal } from './journal';

/**
 * Turns the chaos journal into the recovery story of one run: which stops happened, when, and how long
 * each step took. Pure, so the arithmetic is tested without a browser.
 */

export type StopKind = 'heartbeat' | 'kill' | 'stall' | 'stall-end' | 'lease' | 'reclaim' | 'dead' | 'retry' | 'claim' | 'finish';

export interface Stop {
  id: string;
  kind: StopKind;
  at: number;
  title: string;
  detail: string;
  /** Not an event of its own but worked out from one (a lease running out, a lock's end). */
  inferred: boolean;
  /** Expected, not yet reached. */
  upcoming: boolean;
  /** For finish stops: how the run ended. */
  runState?: string;
}

export interface TimelineStat {
  key: string;
  /** Milliseconds, or a plain count for `count` stats; null while it hasn't happened. */
  value: number | null;
  count?: boolean;
  label: string;
}

export interface Timeline {
  entry: ChaosEntry;
  injectedAt: number;
  stops: Stop[];
  stats: TimelineStat[];
  bracket: { from: number; to: number; label: string } | null;
  /** True once the run ended after the injection: the story is complete and the clock stops. */
  finished: boolean;
  note: string | null;
}

const ms = (iso: string | null | undefined): number => (iso ? Date.parse(iso) : Number.NaN);
const ok = (n: number): boolean => Number.isFinite(n);

/** 840 ms, 3.2 s, 26 s, 1 min 05 s: short enough for a big numeral. */
export function formatSpan(value: number): string {
  if (!ok(value) || value < 0) return '—';
  if (value < 1000) return `${Math.round(value)} ms`;
  if (value < 10_000) {
    const tenths = Math.floor(value / 100) / 10;
    return `${Number.isInteger(tenths) ? tenths.toFixed(0) : tenths.toFixed(1)} s`;
  }
  const seconds = Math.floor(value / 1000);
  if (seconds < 60) return `${seconds} s`;
  return `${Math.floor(seconds / 60)} min ${String(seconds % 60).padStart(2, '0')} s`;
}

/** The latest injection that concerns this run. */
export function latestEntryFor(journal: Journal, runId: string): ChaosEntry | null {
  for (let i = journal.length - 1; i >= 0; i--) {
    const e = journal[i];
    if (e?.type === 'chaos' && e.runIds.includes(runId)) return e;
  }
  return null;
}

function taskEventsAfter(journal: Journal, entryIndex: number, runId: string, from: number): TaskStateChanged[] {
  const out: TaskStateChanged[] = [];
  for (let i = entryIndex + 1; i < journal.length; i++) {
    const e = journal[i];
    if (e?.type === 'task' && e.event.runId === runId && ms(e.event.ts) >= from) out.push(e.event);
  }
  return out.sort((a, b) => ms(a.ts) - ms(b.ts));
}

function runEndAfter(journal: Journal, entryIndex: number, run: RunDetail | undefined, runId: string, from: number) {
  for (let i = entryIndex + 1; i < journal.length; i++) {
    const e = journal[i];
    if (e?.type === 'run' && e.event.runId === runId && isTerminalRunState(e.event.state) && ms(e.event.ts) >= from) {
      return { at: ms(e.event.ts), state: e.event.state };
    }
  }
  // The stream may have dropped it during a reconnect; the refetched run still knows.
  if (run && isTerminalRunState(run.state) && ms(run.finishedAt) >= from) return { at: ms(run.finishedAt), state: run.state };
  return null;
}

const RUN_END_TITLE: Record<string, string> = {
  SUCCEEDED: 'Run succeeded',
  FAILED: 'Run failed',
  CANCELLED: 'Run cancelled',
};

function finishStop(end: { at: number; state: string }): Stop {
  return {
    id: 'finish',
    kind: 'finish',
    at: end.at,
    title: RUN_END_TITLE[end.state] ?? 'Run finished',
    detail: clock(end.at),
    inferred: false,
    upcoming: false,
    runState: end.state,
  };
}

interface HeldOutcome {
  held: HeldTask;
  leaseEnd: number;
  reclaim: TaskStateChanged | null;
  claim: { at: number; attempt: number; workerId: string | null } | null;
  finishedFirst: boolean;
}

/** Follows one task the killed worker was running: its lease, the reaper's reclaim and the next claim. */
function followHeld(journal: Journal, entryIndex: number, held: HeldTask, target: string | null, injectedAt: number, run?: RunDetail): HeldOutcome {
  let leaseEnd = ms(held.leaseUntil);
  for (let i = entryIndex + 1; i < journal.length; i++) {
    const e = journal[i];
    // A heartbeat the worker squeezed out just before it halted moves the deadline.
    if (e?.type === 'lease' && e.event.taskId === held.taskId && (!target || e.event.workerId === target)) {
      const until = ms(e.event.leaseUntil);
      if (ok(until) && (!ok(leaseEnd) || until > leaseEnd)) leaseEnd = until;
    }
  }
  const events = taskEventsAfter(journal, entryIndex, held.runId, injectedAt - 1000).filter((e) => e.taskId === held.taskId);
  const finishedFirst = events.some((e) => e.state === 'SUCCEEDED' && e.attempt === held.attempt);
  const reclaim =
    events.find((e) => e.previousState === 'RUNNING' && (e.state === 'READY' || e.state === 'DEAD') && e.attempt === held.attempt) ?? null;
  let claim: HeldOutcome['claim'] = null;
  const next = events.find((e) => e.state === 'RUNNING' && e.attempt > held.attempt && (!reclaim || ms(e.ts) >= ms(reclaim.ts)));
  if (next) claim = { at: ms(next.ts), attempt: next.attempt, workerId: next.workerId };
  else {
    const now = run?.tasks.find((t) => t.id === held.taskId);
    if (now && now.attempt > held.attempt && ok(ms(now.startedAt))) {
      claim = { at: ms(now.startedAt), attempt: now.attempt, workerId: now.workerId };
    }
  }
  return { held, leaseEnd, reclaim, claim, finishedFirst };
}

function workerKillTimeline(journal: Journal, entryIndex: number, entry: ChaosEntry, runId: string, run: RunDetail | undefined, now: number): Timeline {
  const injectedAt = ms(entry.ts);
  const target = entry.target;
  const stops: Stop[] = [];
  const held = entry.held.filter((h) => h.runId === runId);
  const primary = held[0];
  const heartbeat = ms(primary?.lastHeartbeat);
  if (primary && ok(heartbeat) && heartbeat <= injectedAt) {
    stops.push({ id: 'heartbeat', kind: 'heartbeat', at: heartbeat, title: 'Last heartbeat', detail: clock(heartbeat), inferred: false, upcoming: false });
  }
  stops.push({
    id: 'kill',
    kind: 'kill',
    at: injectedAt,
    title: 'Worker killed',
    detail: `${target ?? 'unknown worker'}, ${clock(injectedAt)}`,
    inferred: false,
    upcoming: false,
  });

  const outcomes = held.map((h) => followHeld(journal, entryIndex, h, target, injectedAt, run));
  const live = outcomes.filter((o) => !o.finishedFirst);
  const end = runEndAfter(journal, entryIndex, run, runId, injectedAt);

  const firstReclaim = live
    .filter((o) => o.reclaim)
    .sort((a, b) => ms(a.reclaim?.ts) - ms(b.reclaim?.ts))[0];
  const reclaimAt = firstReclaim ? ms(firstReclaim.reclaim?.ts) : Number.NaN;
  const leaseEnds = live.map((o) => o.leaseEnd).filter(ok);
  let leaseAt = leaseEnds.length > 0 ? Math.min(...leaseEnds) : Number.NaN;
  // Database and browser clocks can disagree by a little: a lease never ends after its reclaim.
  if (ok(leaseAt) && ok(reclaimAt) && leaseAt > reclaimAt) leaseAt = reclaimAt;
  if (ok(leaseAt) && leaseAt < injectedAt) leaseAt = injectedAt;

  if (ok(leaseAt) && !end) {
    const reached = ok(reclaimAt) || now >= leaseAt;
    stops.push({
      id: 'lease',
      kind: 'lease',
      at: leaseAt,
      title: reached ? 'Lease ran out' : 'Lease runs out',
      detail: reached ? `${formatSpan(leaseAt - injectedAt)} after the kill` : `in ${formatSpan(leaseAt - now)}`,
      inferred: true,
      upcoming: !reached,
    });
  } else if (ok(leaseAt) && (ok(reclaimAt) || leaseAt <= (end?.at ?? now))) {
    stops.push({ id: 'lease', kind: 'lease', at: leaseAt, title: 'Lease ran out', detail: `${formatSpan(leaseAt - injectedAt)} after the kill`, inferred: true, upcoming: false });
  }

  if (firstReclaim?.reclaim) {
    const dead = firstReclaim.reclaim.state === 'DEAD';
    const others = live.filter((o) => o.reclaim).length - 1;
    stops.push({
      id: 'reclaim',
      kind: dead ? 'dead' : 'reclaim',
      at: reclaimAt,
      title: dead ? 'Reclaimed, dead-lettered' : others > 0 ? `Reaper reclaimed ${others + 1} tasks` : 'Reaper reclaimed it',
      detail: `${firstReclaim.held.taskKey}, ${clock(reclaimAt)}`,
      inferred: false,
      upcoming: false,
    });
  }

  const claims = live.map((o) => o.claim).filter((c): c is NonNullable<HeldOutcome['claim']> => c !== null);
  const firstClaim = claims.sort((a, b) => a.at - b.at)[0];
  if (firstClaim) {
    stops.push({
      id: 'claim',
      kind: 'claim',
      at: firstClaim.at,
      // A supervisor may bring the killed worker straight back under the same id.
      title: !firstClaim.workerId ? 'Claimed again' : firstClaim.workerId === target ? 'Restarted worker claims it' : `${firstClaim.workerId} claims it`,
      detail: `attempt ${firstClaim.attempt}, ${clock(firstClaim.at)}`,
      inferred: false,
      upcoming: false,
    });
  }
  // Every task the dead worker held is running again: that is the recovery.
  const recoveredAt = live.length > 0 && claims.length === live.length ? Math.max(...claims.map((c) => c.at)) : Number.NaN;
  if (end) stops.push(finishStop(end));

  let note: string | null = null;
  if (held.length === 0) note = `${target ?? 'That worker'} held no task of this run, so nothing here had to recover.`;
  else if (live.length === 0) note = 'The task finished before the worker went down, so nothing had to recover.';

  const span = (a: number, b: number): number | null => (ok(a) && ok(b) ? Math.max(0, b - a) : null);
  return {
    entry,
    injectedAt,
    stops: stops.sort((a, b) => a.at - b.at),
    stats: [
      { key: 'detect', value: span(injectedAt, reclaimAt), label: 'to detect the dead worker' },
      { key: 'reclaim-claim', value: span(reclaimAt, firstClaim?.at ?? Number.NaN), label: 'from reclaim to a new claim' },
      { key: 'recover', value: span(injectedAt, recoveredAt), label: 'to recover in total' },
      { key: 'finish', value: span(injectedAt, end?.at ?? Number.NaN), label: 'until the run finished' },
    ],
    bracket: ok(recoveredAt)
      ? { from: injectedAt, to: recoveredAt, label: `from kill to a new claim: ${formatSpan(recoveredAt - injectedAt)}` }
      : null,
    finished: !!end,
    note,
  };
}

function databaseStallTimeline(journal: Journal, entryIndex: number, entry: ChaosEntry, runId: string, run: RunDetail | undefined, now: number): Timeline {
  const injectedAt = ms(entry.ts);
  const seconds = entry.seconds ?? 5;
  const releasedAt = injectedAt + seconds * 1000;
  const stops: Stop[] = [
    { id: 'stall', kind: 'stall', at: injectedAt, title: 'Database stalled', detail: `${seconds} s lock, ${clock(injectedAt)}`, inferred: false, upcoming: false },
  ];
  const end = runEndAfter(journal, entryIndex, run, runId, injectedAt);
  const released = now >= releasedAt || (end?.at ?? 0) >= releasedAt;
  stops.push({
    id: 'stall-end',
    kind: 'stall-end',
    at: releasedAt,
    title: released ? 'Lock released' : 'Lock releases',
    detail: released ? clock(releasedAt) : `in ${formatSpan(releasedAt - now)}`,
    inferred: true,
    upcoming: !released,
  });

  const events = taskEventsAfter(journal, entryIndex, runId, injectedAt);
  const failures = events.filter((e) => e.previousState === 'RUNNING' && (e.state === 'READY' || e.state === 'DEAD'));
  const firstFailure = failures[0];
  if (firstFailure) {
    stops.push({
      id: 'retry',
      kind: 'retry',
      at: ms(firstFailure.ts),
      title: failures.length > 1 ? `${failures.length} attempts failed` : 'An attempt failed',
      detail: `${firstFailure.taskKey}, ${clock(firstFailure.ts)}`,
      inferred: false,
      upcoming: false,
    });
  }
  const firstClaim = events.find((e) => e.state === 'RUNNING');
  const claimAt = firstClaim ? ms(firstClaim.ts) : Number.NaN;
  if (firstClaim) {
    stops.push({
      id: 'claim',
      kind: 'claim',
      at: claimAt,
      title: 'Claims resume',
      detail: `${firstClaim.taskKey}, ${clock(claimAt)}`,
      inferred: false,
      upcoming: false,
    });
  }
  if (end) stops.push(finishStop(end));
  const span = (a: number, b: number): number | null => (ok(a) && ok(b) ? Math.max(0, b - a) : null);
  return {
    entry,
    injectedAt,
    stops: stops.sort((a, b) => a.at - b.at),
    stats: [
      { key: 'stall', value: seconds * 1000, label: 'with the task table locked' },
      { key: 'claim', value: span(injectedAt, claimAt), label: 'until claims resumed' },
      { key: 'failed', value: failures.length, count: true, label: failures.length === 1 ? 'attempt failed' : 'attempts failed' },
      { key: 'finish', value: span(injectedAt, end?.at ?? Number.NaN), label: 'until the run finished' },
    ],
    bracket: ok(claimAt) ? { from: injectedAt, to: claimAt, label: `from stall to the next claim: ${formatSpan(claimAt - injectedAt)}` } : null,
    finished: !!end,
    note: null,
  };
}

/** The recovery story of `runId` after its latest injection, or null when nothing was injected. */
export function deriveTimeline(journal: Journal, runId: string, run: RunDetail | undefined, now: number): Timeline | null {
  const entry = latestEntryFor(journal, runId);
  if (!entry) return null;
  const index = journal.indexOf(entry);
  return entry.kind === 'worker.kill'
    ? workerKillTimeline(journal, index, entry, runId, run, now)
    : databaseStallTimeline(journal, index, entry, runId, run, now);
}

/* ---------- Layout ---------- */

export interface PlacedStop {
  stop: Stop;
  x: number;
  side: 'above' | 'below';
}

export interface TimelineLayout {
  width: number;
  stops: PlacedStop[];
  /** The live "now" marker, absent once the run has finished. */
  now: { x: number; side: 'above' | 'below' } | null;
  solid: { from: number; to: number } | null;
  dotted: { from: number; to: number } | null;
  bracket: { from: number; to: number; label: string } | null;
}

const PAD_LEFT = 96;
const PAD_RIGHT = 110;
/** Neighbouring stops sit on opposite sides, so this keeps same-side labels two gaps (200 px) apart. */
const GAP = 100;

/**
 * Places stops on a time axis, then pushes apart any that would touch, so close events stay readable
 * while the gaps still show which step took long.
 */
export function layoutTimeline(timeline: Timeline, width: number, now: number): TimelineLayout {
  type Point = { at: number; stop: Stop | null };
  const points: Point[] = timeline.stops.map((stop) => ({ at: stop.at, stop }));
  const showNow = !timeline.finished;
  if (showNow) points.push({ at: now, stop: null });
  // "now" goes after every reached stop and before every upcoming one, whatever the clocks say.
  points.sort((a, b) => {
    const rank = (p: Point) => (p.stop === null ? 1 : p.stop.upcoming ? 2 : 0);
    const ra = rank(a);
    const rb = rank(b);
    if (ra !== rb && (ra === 1 || rb === 1)) return ra - rb;
    return a.at - b.at;
  });

  const start = points[0]?.at ?? now;
  const end = Math.max(...points.map((p) => p.at));
  const span = Math.max(end - start, 1000);
  let total = Math.max(width, PAD_LEFT + PAD_RIGHT + GAP);
  const inner = total - PAD_LEFT - PAD_RIGHT;
  const xs = points.map((p) => PAD_LEFT + ((p.at - start) / span) * inner);
  for (let i = 1; i < xs.length; i++) xs[i] = Math.max(xs[i] ?? 0, (xs[i - 1] ?? 0) + GAP);
  const last = xs.length - 1;
  if (last >= 0 && (xs[last] ?? 0) > total - PAD_RIGHT) {
    xs[last] = total - PAD_RIGHT;
    for (let i = last - 1; i >= 0; i--) xs[i] = Math.min(xs[i] ?? 0, (xs[i + 1] ?? 0) - GAP);
    if ((xs[0] ?? 0) < PAD_LEFT) {
      // Too many stops for the width: keep the spacing and let the strip scroll.
      xs[0] = PAD_LEFT;
      for (let i = 1; i < xs.length; i++) xs[i] = (xs[i - 1] ?? 0) + GAP;
      total = (xs[last] ?? 0) + PAD_RIGHT;
    }
  }

  const placed: PlacedStop[] = [];
  let nowMark: TimelineLayout['now'] = null;
  let side: 'above' | 'below' = 'above';
  points.forEach((p, i) => {
    const x = Math.round(xs[i] ?? 0);
    if (p.stop) {
      placed.push({ stop: p.stop, x, side });
      side = side === 'above' ? 'below' : 'above';
    } else {
      // The label runs to the right of the line: keep it off the next stop's side, so they never collide.
      nowMark = { x, side: side === 'above' ? 'below' : 'above' };
    }
  });

  const reached = placed.filter((p) => !p.stop.upcoming);
  const first = placed[0];
  const lastReached = reached[reached.length - 1];
  const furthest = Math.max(...placed.map((p) => p.x), (nowMark as TimelineLayout['now'])?.x ?? 0);
  /** The x of the last stop at or before `at` (a bracket can end between stops when several tasks recover). */
  const xOf = (at: number): number => {
    let x = first?.x ?? PAD_LEFT;
    for (const p of placed) if (p.stop.at <= at) x = Math.max(x, p.x);
    return x;
  };
  return {
    width: Math.round(total),
    stops: placed,
    now: nowMark,
    solid: first && lastReached ? { from: first.x, to: lastReached.x } : null,
    dotted: lastReached && furthest > lastReached.x ? { from: lastReached.x, to: furthest } : null,
    bracket: timeline.bracket ? { from: xOf(timeline.bracket.from), to: xOf(timeline.bracket.to), label: timeline.bracket.label } : null,
  };
}
