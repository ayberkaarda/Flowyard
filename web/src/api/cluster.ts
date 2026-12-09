import { ApiError, apiGet } from './client';
import { arr, obj } from './normalize';

/** GET /cluster: the API replicas and which one leads, as the database sees it. */
export interface ClusterInstance {
  instanceId: string;
  role: 'leader' | 'standby';
  connectedAt: string | null;
}

/** The last term that began. For a moment after a takeover it can still name the previous leader. */
export interface ClusterTerm {
  epoch: number;
  instanceId: string | null;
  since: string | null;
}

export interface ClusterTiming {
  acquireIntervalMillis: number;
  demoteAfterMillis: number;
  sessionTimeoutMillis: number;
}

export interface ClusterSnapshot {
  /** The replica that answered this read. */
  servedBy: string | null;
  /** Who holds the leader lock now; null while an election is under way. */
  leaderInstanceId: string | null;
  /** Null before the first term, and when election is switched off. */
  term: ClusterTerm | null;
  instances: ClusterInstance[];
  timing: ClusterTiming | null;
}

export const clusterKeys = {
  snapshot: ['cluster'] as const,
  view: ['cluster-view'] as const,
};

const str = (v: unknown): string | null => (typeof v === 'string' && v !== '' ? v : null);
const millis = (v: unknown): number | null => (typeof v === 'number' && Number.isFinite(v) && v > 0 ? v : null);

export function toClusterSnapshot(raw: unknown): ClusterSnapshot {
  const o = obj(raw);
  const leaderInstanceId = str(o.leaderInstanceId);
  const t = obj(o.term);
  const epoch = t.epoch;
  const term: ClusterTerm | null =
    typeof epoch === 'number' && Number.isInteger(epoch) && epoch >= 0
      ? { epoch, instanceId: str(t.instanceId), since: str(t.since) }
      : null;
  const seen = new Set<string>();
  const instances: ClusterInstance[] = [];
  for (const item of arr(o.instances)) {
    const io = obj(item);
    const instanceId = str(io.instanceId);
    if (!instanceId || seen.has(instanceId)) continue;
    seen.add(instanceId);
    // The lock holder is the leader, whatever the row says; everyone else is waiting their turn.
    const role = leaderInstanceId !== null ? (instanceId === leaderInstanceId ? 'leader' : 'standby') : io.role === 'leader' ? 'leader' : 'standby';
    instances.push({ instanceId, role, connectedAt: str(io.connectedAt) });
  }
  instances.sort((a, b) => (a.role === b.role ? a.instanceId.localeCompare(b.instanceId) : a.role === 'leader' ? -1 : 1));
  const tm = obj(o.timing);
  const acquire = millis(tm.acquireIntervalMillis);
  const demote = millis(tm.demoteAfterMillis);
  const session = millis(tm.sessionTimeoutMillis);
  const timing = acquire !== null && demote !== null && session !== null ? { acquireIntervalMillis: acquire, demoteAfterMillis: demote, sessionTimeoutMillis: session } : null;
  return { servedBy: str(o.servedBy), leaderInstanceId, term, instances, timing };
}

/** One read of /cluster. `null` means this API has no such endpoint (an older build): hide the control plane. */
export async function fetchCluster(signal?: AbortSignal): Promise<ClusterSnapshot | null> {
  try {
    return toClusterSnapshot(await apiGet('/cluster', signal));
  } catch (error) {
    if (error instanceof ApiError && error.status === 404) return null;
    throw error;
  }
}
