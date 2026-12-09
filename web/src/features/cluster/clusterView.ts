import type { ClusterInstance, ClusterSnapshot } from '../../api/cluster';
import type { LeaderChanged } from '../../events/eventTypes';

/**
 * What the dashboard knows about the control plane: the latest /cluster read with every
 * leader.changed folded in, and the handovers it saw. Reads and events may arrive in any order;
 * the epoch decides which is newer, so applying the same thing twice or an old thing late
 * changes nothing.
 */

/** A new term the dashboard saw begin. */
export interface Handover {
  epoch: number;
  /** The leader of the last term the dashboard knew; null when it never knew one. */
  from: string | null;
  to: string | null;
  /** When the new term began, by the database clock. */
  at: string | null;
  /** Terms that began and ended between two of the dashboard's looks. */
  missed: number;
  /**
   * How long the cluster went without a leader as this dashboard saw it, in its own clock:
   * from the first sign of trouble to the news of the new term (`measured`), or, when it saw no
   * trouble, from the last look that showed the old leader healthy (`upper`, an upper bound).
   */
  gapMs: number | null;
  bound: 'measured' | 'upper';
}

export interface ClusterView {
  snapshot: ClusterSnapshot;
  /** Newest first. */
  handovers: Handover[];
  /** Client time of the first sign of trouble with the leader since it was last seen healthy. */
  troubleSince: number | null;
  /** Client time of the last look that showed a leader holding the current term. */
  healthyAt: number | null;
}

export const MAX_HANDOVERS = 8;

const epochOf = (view: ClusterView): number | null => view.snapshot.term?.epoch ?? null;

function healthy(snapshot: ClusterSnapshot): boolean {
  return snapshot.leaderInstanceId !== null && (snapshot.term === null || snapshot.term.instanceId === snapshot.leaderInstanceId);
}

/**
 * The replica list after a new term began: the new leader leads, and the old one is dropped, since a
 * lock is only released when its session ends (a replica that lives on comes back with the next read).
 */
function withLeader(instances: readonly ClusterInstance[], leader: string, previous: string | null): ClusterInstance[] {
  const out: ClusterInstance[] = instances
    .filter((i) => i.instanceId === leader || i.instanceId !== previous)
    .map((i) => ({ ...i, role: i.instanceId === leader ? 'leader' : 'standby' }));
  if (!out.some((i) => i.instanceId === leader)) out.unshift({ instanceId: leader, role: 'leader', connectedAt: null });
  return out.sort((a, b) => (a.role === b.role ? 0 : a.role === 'leader' ? -1 : 1));
}

function recordHandover(view: ClusterView, epoch: number, to: string | null, at: string | null, now: number): Handover[] {
  const previous = view.snapshot.term;
  const from = previous?.instanceId ?? view.snapshot.leaderInstanceId;
  const missed = previous ? Math.max(0, epoch - previous.epoch - 1) : 0;
  let gapMs: number | null = null;
  let bound: Handover['bound'] = 'measured';
  if (view.troubleSince !== null) gapMs = Math.max(0, now - view.troubleSince);
  else if (view.healthyAt !== null) {
    gapMs = Math.max(0, now - view.healthyAt);
    bound = 'upper';
  }
  const entry: Handover = { epoch, from, to, at, missed, gapMs, bound };
  return [entry, ...view.handovers.filter((h) => h.epoch !== epoch)].sort((a, b) => b.epoch - a.epoch).slice(0, MAX_HANDOVERS);
}

/** Folds one /cluster read in. A read older than what the view holds (a lower epoch) is dropped. */
export function applySnapshot(view: ClusterView | null, snapshot: ClusterSnapshot, now: number): ClusterView {
  if (!view) {
    const ok = healthy(snapshot);
    return { snapshot, handovers: [], troubleSince: ok ? null : now, healthyAt: ok ? now : null };
  }
  const current = epochOf(view);
  const next = snapshot.term?.epoch ?? null;
  if (current !== null && next !== null && next < current) return view;
  const handovers = current !== null && next !== null && next > current ? recordHandover(view, next, snapshot.term?.instanceId ?? null, snapshot.term?.since ?? null, now) : view.handovers;
  const newTerm = handovers !== view.handovers;
  if (healthy(snapshot)) return { snapshot, handovers, troubleSince: null, healthyAt: now };
  if (snapshot.leaderInstanceId === null) {
    // Nobody holds the lock: an election is under way. A new term just recorded closed the last gap.
    return { snapshot, handovers, troubleSince: newTerm ? now : (view.troubleSince ?? now), healthyAt: view.healthyAt };
  }
  // A new holder whose term is not committed yet: the handover is all but done; keep counting.
  return { snapshot, handovers, troubleSince: newTerm ? null : view.troubleSince, healthyAt: view.healthyAt };
}

/** Folds one leader.changed in. Idempotent: an epoch the view already holds, or an older one, changes nothing. */
export function applyLeaderChanged(view: ClusterView | null, event: LeaderChanged, now: number): ClusterView | null {
  // Without a first read there is no replica list to place the leader in; the read this event triggers fills it.
  if (!view) return view;
  const current = epochOf(view);
  if (current !== null && event.epoch <= current) return view;
  const handovers = current !== null ? recordHandover(view, event.epoch, event.instanceId, event.ts || null, now) : view.handovers;
  return {
    snapshot: {
      ...view.snapshot,
      leaderInstanceId: event.instanceId,
      term: { epoch: event.epoch, instanceId: event.instanceId, since: event.ts || null },
      instances: withLeader(view.snapshot.instances, event.instanceId, view.snapshot.term?.instanceId ?? null),
    },
    handovers,
    troubleSince: null,
    healthyAt: now,
  };
}

/** A sign that the leader may be gone: the stream dropped, or /cluster could not be read. */
export function noteTrouble(view: ClusterView | null, now: number): ClusterView | null {
  if (!view || view.troubleSince !== null) return view;
  return { ...view, troubleSince: now };
}

export type IndicatorState =
  | { kind: 'hidden' }
  | { kind: 'leader'; leader: string; replicas: number }
  | { kind: 'electing'; replicas: number };

/** What the shell shows. One replica and several read the same; the pip count tells them apart. */
export function indicatorState(view: ClusterView | null): IndicatorState {
  if (!view) return { kind: 'hidden' };
  const replicas = view.snapshot.instances.length;
  const leader = view.snapshot.leaderInstanceId;
  return leader ? { kind: 'leader', leader, replicas: Math.max(1, replicas) } : { kind: 'electing', replicas };
}

/** Durations of a handover: 1.1 s, 12 s, 2 min 05 s; an upper bound reads "≤ 2.1 s". */
export function formatGap(gapMs: number | null, bound: Handover['bound'] = 'measured'): string {
  if (gapMs === null || !Number.isFinite(gapMs) || gapMs < 0) return '—';
  let text: string;
  if (gapMs < 100) text = '< 0.1 s';
  else if (gapMs < 10_000) text = `${(gapMs / 1000).toFixed(1)} s`;
  else if (gapMs < 60_000) text = `${Math.round(gapMs / 1000)} s`;
  else {
    const s = Math.round(gapMs / 1000);
    text = `${Math.floor(s / 60)} min ${String(s % 60).padStart(2, '0')} s`;
  }
  return bound === 'upper' ? `≤ ${text}` : text;
}
