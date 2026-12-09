import { useQuery, useQueryClient, type QueryClient } from '@tanstack/react-query';
import { clusterKeys } from '../../api/cluster';
import type { ClusterView } from './clusterView';

/**
 * The control-plane view lives in the query cache, next to everything else the session knows,
 * so sign-out clears it. `/cluster` reads and leader.changed events both write it.
 */
export interface ClusterState {
  /** False when the API has no /cluster (an older build); null until the first answer. */
  supported: boolean | null;
  view: ClusterView | null;
  /** The last read failed (the database or the API was unreachable). */
  failed: boolean;
}

export const EMPTY_CLUSTER: ClusterState = { supported: null, view: null, failed: false };

export function readCluster(client: QueryClient): ClusterState {
  return client.getQueryData<ClusterState>(clusterKeys.view) ?? EMPTY_CLUSTER;
}

export function updateCluster(client: QueryClient, fn: (state: ClusterState) => ClusterState): void {
  const current = readCluster(client);
  const next = fn(current);
  if (next !== current) client.setQueryData(clusterKeys.view, next);
}

export function useClusterState(): ClusterState {
  const client = useQueryClient();
  const { data } = useQuery({
    queryKey: clusterKeys.view,
    // Never fetched: ClusterSync and the event stream write it. Reading returns what is there.
    queryFn: () => readCluster(client),
    staleTime: Infinity,
    gcTime: Infinity,
    refetchOnWindowFocus: false,
  });
  return data ?? EMPTY_CLUSTER;
}
