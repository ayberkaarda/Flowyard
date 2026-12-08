import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { isChaosKind, type ChaosKind } from '../events/eventTypes';
import { ApiError, apiGet, apiPost } from './client';
import { arr, obj } from './normalize';

/** GET /chaos: whether chaos is switched on, and the workers seen recently. */
export interface ChaosWorker {
  workerId: string;
  lastSeen: string | null;
  busySlots: number;
  /** One per process start: a restarted worker keeps its id but gets a new incarnation. */
  incarnation: string | null;
}

export interface ChaosStatus {
  enabled: boolean;
  /** A database stall holds the task table right now. */
  stallInProgress: boolean;
  workers: ChaosWorker[];
}

export const chaosKeys = {
  status: ['chaos'] as const,
  journal: ['chaos-journal'] as const,
};

export function toChaosStatus(raw: unknown): ChaosStatus {
  const o = obj(raw);
  const workers = arr(o.workers)
    .map((w): ChaosWorker => {
      const wo = obj(w);
      return {
        workerId: typeof wo.workerId === 'string' ? wo.workerId : '',
        lastSeen: typeof wo.lastSeen === 'string' ? wo.lastSeen : null,
        busySlots: typeof wo.busySlots === 'number' ? wo.busySlots : 0,
        incarnation: typeof wo.incarnation === 'string' && wo.incarnation !== '' ? wo.incarnation : null,
      };
    })
    .filter((w) => w.workerId !== '')
    .sort((a, b) => a.workerId.localeCompare(b.workerId));
  return { enabled: o.enabled === true, stallInProgress: o.stallInProgress === true, workers };
}

/** The 202 answer to a chaos request: the same fields the stream's chaos.injected carries. */
export interface ChaosAction {
  id: string | null;
  kind: ChaosKind | null;
  target: string | null;
  seconds: number | null;
  ts: string | null;
}

export function toChaosAction(raw: unknown): ChaosAction {
  const o = obj(raw);
  return {
    id: typeof o.id === 'number' || typeof o.id === 'string' ? String(o.id) : null,
    kind: isChaosKind(o.kind) ? o.kind : null,
    target: typeof o.target === 'string' ? o.target : null,
    seconds: typeof o.seconds === 'number' ? o.seconds : null,
    ts: typeof o.ts === 'string' && !Number.isNaN(Date.parse(o.ts)) ? new Date(o.ts).toISOString() : null,
  };
}

/** Older APIs answered 404 when chaos was off; today it is 200 with enabled: false. Both hide the strip. */
const DISABLED: ChaosStatus = { enabled: false, stallInProgress: false, workers: [] };

export function useChaosStatus(options: { poll?: boolean } = {}) {
  return useQuery({
    queryKey: chaosKeys.status,
    queryFn: async ({ signal }) => {
      try {
        return toChaosStatus(await apiGet('/chaos', signal));
      } catch (error) {
        if (error instanceof ApiError && error.status === 404) return DISABLED;
        throw error;
      }
    },
    // Workers come and go (a killed one disappears): keep the menu honest while it is on screen.
    // A stall lasts seconds: look again soon so the buttons come back as it ends.
    refetchInterval: (query) => (options.poll && query.state.data?.enabled ? (query.state.data.stallInProgress ? 1000 : 5000) : false),
    retry: (count, error) => !(error instanceof ApiError && error.status < 500) && count < 2,
  });
}

/** The worker process to kill, as the operator saw it when they asked. */
export interface KillTarget {
  workerId: string;
  incarnation: string | null;
}

export function useKillWorker() {
  const client = useQueryClient();
  return useMutation({
    // With the incarnation the API refuses (404) a worker that restarted since the operator picked it.
    mutationFn: async (target: KillTarget) => {
      const query = target.incarnation ? `?incarnation=${encodeURIComponent(target.incarnation)}` : '';
      return toChaosAction(await apiPost(`/chaos/workers/${encodeURIComponent(target.workerId)}/kill${query}`));
    },
    onSettled: () => {
      void client.invalidateQueries({ queryKey: chaosKeys.status });
    },
  });
}

export const STALL_SECONDS = 5;

export function useStallDatabase() {
  const client = useQueryClient();
  return useMutation({
    mutationFn: async (seconds: number) => toChaosAction(await apiPost(`/chaos/database/stall?seconds=${String(seconds)}`)),
    onSettled: () => {
      void client.invalidateQueries({ queryKey: chaosKeys.status });
    },
  });
}
