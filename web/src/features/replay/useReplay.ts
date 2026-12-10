import { useQueryClient } from '@tanstack/react-query';
import { useEffect, useRef, useState, useSyncExternalStore } from 'react';
import { fetchHistoryPage, fetchHistorySnapshot } from '../../api/history';
import type { FoldContext } from './fold';
import { ReplayLoader, type LoaderState } from './loader';

const noopSubscribe = () => () => undefined;

/**
 * One history loader per run and fold context. Every cache update of the run (an event of the
 * run, a resync, a refetch after a reconnect) wakes it; the stream itself is never parsed here.
 */
export function useReplayLoader(runId: string, ctx: FoldContext, initial: number | null): { loader: ReplayLoader | null; state: LoaderState | null } {
  const client = useQueryClient();
  const initialRef = useRef(initial);
  const [loader, setLoader] = useState<ReplayLoader | null>(null);

  useEffect(() => {
    const created = new ReplayLoader({
      fetchPage: (afterSeq, signal, limit) => fetchHistoryPage(runId, afterSeq, signal, limit),
      fetchSnapshot: (tx, signal) => fetchHistorySnapshot(runId, tx, signal),
      ctx,
      initial: initialRef.current,
    });
    setLoader(created);
    created.start();
    const unsubscribe = client.getQueryCache().subscribe((event) => {
      const key = event.query.queryKey as readonly unknown[];
      if (event.type === 'updated' && key[0] === 'run' && key[1] === runId) created.wake();
    });
    return () => {
      unsubscribe();
      created.dispose();
    };
  }, [client, runId, ctx]);

  const live = loader && !loader.isDisposed() ? loader : null;
  const state = useSyncExternalStore(live ? live.subscribe : noopSubscribe, () => (live ? live.getState() : null));
  return { loader: live, state };
}
