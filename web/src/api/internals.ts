import { useQuery } from '@tanstack/react-query';
import { toClaimPlan } from '../features/internals/plan';
import { apiGet } from './client';

export const internalsKeys = {
  claimPlan: ['internals', 'claim-plan'] as const,
};

/** GET /internals/claim-plan. Fetched on visit and on refresh only: every call runs EXPLAIN ANALYZE. */
export function useClaimPlan() {
  return useQuery({
    queryKey: internalsKeys.claimPlan,
    queryFn: async ({ signal }) => toClaimPlan(await apiGet('/internals/claim-plan', signal)),
    staleTime: Infinity,
    refetchOnWindowFocus: false,
    // The page has its own refresh and try-again buttons: show a failure at once.
    retry: false,
  });
}
