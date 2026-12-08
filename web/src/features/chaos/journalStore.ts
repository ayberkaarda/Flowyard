import { useQuery, useQueryClient, type QueryClient } from '@tanstack/react-query';
import { chaosKeys } from '../../api/chaos';
import type { RunDetail } from '../../api/types';
import { EMPTY_JOURNAL, type Journal } from './journal';

/** The journal lives in the query cache next to the runs it describes, so sign-out clears both. */

export function cachedRuns(client: QueryClient): RunDetail[] {
  return client
    .getQueriesData<RunDetail>({ queryKey: ['run'] })
    .map(([, run]) => run)
    .filter((run): run is RunDetail => !!run && Array.isArray(run.tasks));
}

export function updateJournal(client: QueryClient, fn: (journal: Journal) => Journal): void {
  const current = client.getQueryData<Journal>(chaosKeys.journal) ?? EMPTY_JOURNAL;
  const next = fn(current);
  if (next !== current) client.setQueryData(chaosKeys.journal, next);
}

export function useChaosJournal(): Journal {
  const client = useQueryClient();
  const { data } = useQuery({
    queryKey: chaosKeys.journal,
    // Never fetched: the stream and the chaos buttons write it. Reading returns what is there.
    queryFn: () => client.getQueryData<Journal>(chaosKeys.journal) ?? EMPTY_JOURNAL,
    staleTime: Infinity,
    gcTime: Infinity,
    refetchOnWindowFocus: false,
  });
  return data ?? EMPTY_JOURNAL;
}
