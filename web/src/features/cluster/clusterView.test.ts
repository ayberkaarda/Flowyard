import { describe, expect, it } from 'vitest';
import { toClusterSnapshot, type ClusterSnapshot } from '../../api/cluster';
import { parseEvent, type LeaderChanged } from '../../events/eventTypes';
import { applyLeaderChanged, applySnapshot, formatGap, indicatorState, MAX_HANDOVERS, noteTrouble, type ClusterView } from './clusterView';

const A = '0f9e8d7c6b5a';
const B = 'a1b2c3d4e5f6';
const C = 'c3c3c3c3c3c3';
const T0 = Date.parse('2026-12-09T10:00:00.000Z');

function snap(epoch: number, leader: string | null, holder: string | null = leader, replicas: string[] = [A, B]): ClusterSnapshot {
  return toClusterSnapshot({
    servedBy: B,
    leaderInstanceId: holder,
    term: { epoch, instanceId: leader, since: new Date(T0 + epoch * 60_000).toISOString() },
    instances: replicas.map((id) => ({ instanceId: id, role: id === holder ? 'leader' : 'standby', connectedAt: '2026-12-09T09:00:00Z' })),
    timing: { acquireIntervalMillis: 1000, demoteAfterMillis: 4000, sessionTimeoutMillis: 6000 },
  });
}

const changed = (epoch: number, instanceId: string): LeaderChanged => ({
  type: 'leader.changed',
  epoch,
  instanceId,
  ts: new Date(T0 + epoch * 60_000).toISOString(),
});

const start = (): ClusterView => applySnapshot(null, snap(7, A), T0);

describe('the /cluster answer', () => {
  it('is normalised: the lock holder leads, everyone else stands by, the leader first', () => {
    const s = toClusterSnapshot({
      servedBy: B,
      leaderInstanceId: B,
      term: { epoch: 3, instanceId: B, since: 'x' },
      instances: [
        { instanceId: A, role: 'leader' },
        { instanceId: B, role: 'standby', connectedAt: '2026-12-09T09:00:00Z' },
        { instanceId: B },
        { role: 'standby' },
      ],
      timing: { acquireIntervalMillis: 1000 },
    });
    expect(s.instances.map((i) => [i.instanceId, i.role])).toEqual([
      [B, 'leader'],
      [A, 'standby'],
    ]);
    expect(s.term).toEqual({ epoch: 3, instanceId: B, since: 'x' });
    expect(s.timing).toBeNull();
  });

  it('keeps a null leader (an election under way) and a null term (election switched off)', () => {
    expect(toClusterSnapshot({ leaderInstanceId: null, term: null, instances: [] })).toMatchObject({ leaderInstanceId: null, term: null, servedBy: null });
  });
});

describe('the leader.changed event', () => {
  it('is parsed without a run id, and refused without an epoch or a leader', () => {
    expect(parseEvent('leader.changed', JSON.stringify({ epoch: 8, instanceId: B, ts: 't' }))).toEqual({ type: 'leader.changed', epoch: 8, instanceId: B, ts: 't' });
    expect(parseEvent('leader.changed', JSON.stringify({ epoch: '8', instanceId: B }))).toBeNull();
    expect(parseEvent('leader.changed', JSON.stringify({ epoch: 0, instanceId: B }))).toBeNull();
    expect(parseEvent('leader.changed', JSON.stringify({ epoch: 8 }))).toBeNull();
  });

  it('makes the new instance the leader and records the handover', () => {
    const view = applyLeaderChanged(start(), changed(8, B), T0 + 3000);
    expect(view?.snapshot.leaderInstanceId).toBe(B);
    expect(view?.snapshot.term?.epoch).toBe(8);
    // The old leader's session ended with its lock: it is off the list until a read shows it back.
    expect(view?.snapshot.instances.map((i) => [i.instanceId, i.role])).toEqual([[B, 'leader']]);
    expect(view?.handovers).toEqual([
      { epoch: 8, from: A, to: B, at: changed(8, B).ts, missed: 0, gapMs: 3000, bound: 'upper' },
    ]);
  });

  it('is idempotent: the same event twice changes nothing the second time', () => {
    const once = applyLeaderChanged(start(), changed(8, B), T0 + 1000);
    const twice = applyLeaderChanged(once, changed(8, B), T0 + 9000);
    expect(twice).toBe(once);
    expect(twice?.handovers).toHaveLength(1);
  });

  it('ignores an epoch at or below the one the view holds', () => {
    const view = start();
    expect(applyLeaderChanged(view, changed(7, B), T0 + 1000)).toBe(view);
    expect(applyLeaderChanged(view, changed(6, B), T0 + 1000)).toBe(view);
  });

  it('keeps the newest term when events arrive out of order', () => {
    const nine = applyLeaderChanged(start(), changed(9, C), T0 + 2000);
    const late = applyLeaderChanged(nine, changed(8, B), T0 + 2500);
    expect(late).toBe(nine);
    expect(late?.snapshot.leaderInstanceId).toBe(C);
    // The term in between was never seen: the handover says so.
    expect(late?.handovers[0]).toMatchObject({ epoch: 9, from: A, to: C, missed: 1 });
  });

  it('waits for the first read when nothing is known yet', () => {
    expect(applyLeaderChanged(null, changed(8, B), T0)).toBeNull();
  });

  it('adds a leader the replica list did not hold yet', () => {
    const view = applyLeaderChanged(start(), changed(8, C), T0 + 1000);
    expect(view?.snapshot.instances.map((i) => [i.instanceId, i.role])).toEqual([
      [C, 'leader'],
      [B, 'standby'],
    ]);
  });

  it('keeps at most the last few handovers, newest first', () => {
    let view: ClusterView | null = start();
    for (let e = 8; e < 8 + MAX_HANDOVERS + 3; e++) view = applyLeaderChanged(view, changed(e, e % 2 ? A : B), T0 + e * 1000);
    expect(view?.handovers).toHaveLength(MAX_HANDOVERS);
    expect(view?.handovers[0]?.epoch).toBe(7 + MAX_HANDOVERS + 3);
  });
});

describe('handover durations', () => {
  it('are measured from the first sign of trouble to the news of the new term', () => {
    let view: ClusterView | null = start();
    view = noteTrouble(view, T0 + 10_000); // the stream dropped
    view = noteTrouble(view, T0 + 10_400); // a later sign does not move the start
    view = applyLeaderChanged(view, changed(8, B), T0 + 11_200);
    expect(view?.handovers[0]).toMatchObject({ gapMs: 1200, bound: 'measured' });
    expect(view?.troubleSince).toBeNull();
  });

  it('start when a read shows nobody holding the lock', () => {
    let view: ClusterView = applySnapshot(start(), snap(7, A, null, [B]), T0 + 20_000);
    expect(view.troubleSince).toBe(T0 + 20_000);
    expect(indicatorState(view)).toEqual({ kind: 'electing', replicas: 1 });
    view = applySnapshot(view, snap(8, B, B, [B]), T0 + 20_900);
    expect(view.handovers[0]).toMatchObject({ epoch: 8, from: A, to: B, gapMs: 900, bound: 'measured' });
    expect(indicatorState(view)).toEqual({ kind: 'leader', leader: B, replicas: 1 });
  });

  it('are an upper bound when no trouble was seen: since the old leader was last seen healthy', () => {
    let view = applySnapshot(start(), snap(7, A), T0 + 5000);
    view = applySnapshot(view, snap(8, B), T0 + 10_000);
    expect(view.handovers[0]).toMatchObject({ gapMs: 5000, bound: 'upper' });
  });

  it('clear when a blip ends without a new term', () => {
    let view: ClusterView | null = noteTrouble(start(), T0 + 1000);
    view = applySnapshot(view, snap(7, A), T0 + 1500);
    expect(view.troubleSince).toBeNull();
    expect(view.handovers).toEqual([]);
  });

  it('read 1.1 s, 12 s, 2 min 05 s, and "≤" for an upper bound', () => {
    expect(formatGap(1149)).toBe('1.1 s');
    expect(formatGap(40)).toBe('< 0.1 s');
    expect(formatGap(12_400)).toBe('12 s');
    expect(formatGap(125_000)).toBe('2 min 05 s');
    expect(formatGap(2100, 'upper')).toBe('≤ 2.1 s');
    expect(formatGap(null)).toBe('—');
  });
});

describe('reads and events together', () => {
  it('drops a read older than an event already applied (fetched before, answered after)', () => {
    const afterEvent = applyLeaderChanged(start(), changed(8, B), T0 + 1000);
    const staleRead = applySnapshot(afterEvent, snap(7, A, null), T0 + 1200);
    expect(staleRead).toBe(afterEvent);
  });

  it('takes a read of the same epoch: the replica list and timing fill in', () => {
    const afterEvent = applyLeaderChanged(start(), changed(8, C), T0 + 1000);
    const read = applySnapshot(afterEvent, snap(8, C, C, [B, C]), T0 + 1300);
    expect(read.snapshot.instances.map((i) => i.instanceId)).toEqual([C, B]);
    expect(read.handovers).toHaveLength(1);
  });

  it('records one handover when a read sees the new term before the event does', () => {
    const read = applySnapshot(start(), snap(8, B), T0 + 1000);
    const event = applyLeaderChanged(read, changed(8, B), T0 + 1100);
    expect(event).toBe(read);
    expect(read.handovers.map((h) => h.epoch)).toEqual([8]);
  });

  it('shows who holds the lock while the new term is not committed yet', () => {
    const view = applySnapshot(start(), snap(7, A, B), T0 + 1000);
    expect(indicatorState(view)).toEqual({ kind: 'leader', leader: B, replicas: 2 });
    expect(view.handovers).toEqual([]);
  });
});

describe('the shell indicator', () => {
  it('is hidden until the control plane is known', () => {
    expect(indicatorState(null)).toEqual({ kind: 'hidden' });
  });

  it('names the leader of a single replica', () => {
    expect(indicatorState(applySnapshot(null, snap(1, A, A, [A]), T0))).toEqual({ kind: 'leader', leader: A, replicas: 1 });
  });

  it('counts the replicas when there are several', () => {
    expect(indicatorState(start())).toEqual({ kind: 'leader', leader: A, replicas: 2 });
  });

  it('says an election is under way while nobody holds the lock', () => {
    expect(indicatorState(applySnapshot(null, snap(7, A, null, [B]), T0))).toEqual({ kind: 'electing', replicas: 1 });
  });

  it('shows the one replica when election is switched off (no term)', () => {
    const off = toClusterSnapshot({ servedBy: A, leaderInstanceId: A, term: null, instances: [{ instanceId: A, role: 'leader' }] });
    const view = applySnapshot(null, off, T0);
    expect(indicatorState(view)).toEqual({ kind: 'leader', leader: A, replicas: 1 });
    expect(view.troubleSince).toBeNull();
  });
});
