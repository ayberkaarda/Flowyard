import { useQuery, useQueryClient } from '@tanstack/react-query';
import { useEffect, useRef } from 'react';
import { clusterKeys, fetchCluster } from '../../api/cluster';
import { useToast } from '../../components/toastContext';
import { useStreamStatus } from '../../events/streamContext';
import { updateCluster, useClusterState } from './clusterStore';
import { applySnapshot, noteTrouble } from './clusterView';

/** /cluster is read on every stream open (see the dispatcher's resync), on leader.changed and every 5 s. */
export const CLUSTER_POLL_MS = 5000;

const LEADER_TOAST = 'leader-changed';

/**
 * Keeps the control-plane view current for the whole shell. Renders nothing: the indicator and the
 * Internals card read the view from the cache.
 */
export function ClusterSync() {
  const client = useQueryClient();
  const toast = useToast();
  const status = useStreamStatus();
  const { view } = useClusterState();

  useQuery({
    queryKey: clusterKeys.snapshot,
    queryFn: async ({ signal }) => {
      try {
        const snapshot = await fetchCluster(signal);
        const now = Date.now();
        updateCluster(client, (state) =>
          snapshot === null
            ? { supported: false, view: null, failed: false }
            : { supported: true, view: applySnapshot(state.view, snapshot, now), failed: false },
        );
        return snapshot;
      } catch (error) {
        if (!signal.aborted) {
          const now = Date.now();
          updateCluster(client, (state) => ({ ...state, view: noteTrouble(state.view, now), failed: true }));
        }
        throw error;
      }
    },
    // An API without /cluster answers 404 once; there is nothing to poll after that.
    refetchInterval: (query) => (query.state.status === 'success' && query.state.data === null ? false : CLUSTER_POLL_MS),
    retry: false,
    refetchOnWindowFocus: true,
  });

  // A dropped stream is the first sign of a replica going away: start the handover clock.
  useEffect(() => {
    if (status.kind === 'reconnecting') {
      const now = Date.now();
      updateCluster(client, (state) => ({ ...state, view: noteTrouble(state.view, now) }));
    }
  }, [client, status.kind]);

  // Every new term this session sees is announced once.
  const newest = view?.handovers[0];
  const announced = useRef<number | null>(null);
  useEffect(() => {
    if (!newest || newest.epoch === announced.current) return;
    announced.current = newest.epoch;
    if (newest.to) toast.show({ tone: 'success', key: LEADER_TOAST, message: `Leader is now ${newest.to} (epoch ${newest.epoch}).` });
  }, [newest, toast]);

  return null;
}
