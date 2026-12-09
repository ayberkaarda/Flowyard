import { keepPreviousData, useInfiniteQuery, useMutation, useQuery, useQueryClient, type QueryClient } from '@tanstack/react-query';
import { prependFiring, removeFromList, replaceInList, type FiringPages } from '../features/triggers/triggerView';
import { apiGet } from './client';
import { arr, obj, toRunSummary } from './normalize';
import { RUNS_PAGE_SIZE } from './queries';
import type { Page, RunSummary } from './types';
import { triggersApi, type Trigger, type TriggerInput, type TriggerList } from './triggers';

export const FIRINGS_PAGE_SIZE = 50;

export const triggerKeys = {
  list: ['triggers'] as const,
  details: ['trigger'] as const,
  detail: (id: string) => ['trigger', id] as const,
  firingsAll: ['trigger-firings'] as const,
  firings: (id: string) => ['trigger-firings', id] as const,
  deleted: (id: string) => ['trigger-deleted', id] as const,
  /** Under the runs key on purpose: the live run updates of every runs list reach it too. */
  runs: (id: string) => ['runs', `trigger:${id}`, 0] as const,
  preview: (expression: string, timezone: string) => ['trigger-preview', expression, timezone] as const,
  webhooksOff: ['trigger-webhooks-off'] as const,
};

export function useTriggers() {
  return useQuery({ queryKey: triggerKeys.list, queryFn: ({ signal }) => triggersApi.list(signal) });
}

export function useTrigger(id: string) {
  return useQuery({ queryKey: triggerKeys.detail(id), enabled: !!id, queryFn: ({ signal }) => triggersApi.get(id, signal) });
}

export function useTriggerFirings(id: string) {
  return useInfiniteQuery({
    queryKey: triggerKeys.firings(id),
    enabled: !!id,
    initialPageParam: null as number | null,
    queryFn: ({ pageParam, signal }) => triggersApi.firings(id, pageParam, FIRINGS_PAGE_SIZE, signal),
    getNextPageParam: (last) => last.nextBeforeId,
  });
}

/** The latest runs this trigger started, so the history can show each run's live state. */
export function useTriggerRuns(id: string) {
  return useQuery({
    queryKey: triggerKeys.runs(id),
    enabled: !!id,
    queryFn: async ({ signal }): Promise<Page<RunSummary>> => {
      const q = new URLSearchParams({ trigger: id, page: '0', size: String(RUNS_PAGE_SIZE) });
      const o = obj(await apiGet(`/runs?${q.toString()}`, signal));
      const items = arr(o.items).map(toRunSummary);
      return { items, page: 0, size: items.length, total: typeof o.total === 'number' ? o.total : items.length };
    },
  });
}

/** POST /triggers/preview: normalized form, minimum interval and next times, or the API's refusal. */
export function useCronPreview(expression: string, timezone: string, enabled = true) {
  const expr = expression.trim();
  return useQuery({
    queryKey: triggerKeys.preview(expr, timezone),
    enabled: enabled && expr !== '' && timezone !== '',
    queryFn: () => triggersApi.preview(expr, timezone, 5),
    retry: false,
    staleTime: 60_000,
    placeholderData: keepPreviousData,
  });
}

/** Set by the stream when the open trigger is deleted elsewhere. */
export function useTriggerDeleted(id: string): boolean {
  const { data } = useQuery({ queryKey: triggerKeys.deleted(id), queryFn: () => false, staleTime: Infinity, enabled: false });
  return data === true;
}

export function useWebhooksLearnedOff(): boolean {
  const { data } = useQuery({ queryKey: triggerKeys.webhooksOff, queryFn: () => false, staleTime: Infinity, enabled: false });
  return data === true;
}

/** Stores a trigger the API answered with in every cache that shows it. */
export function storeTrigger(client: QueryClient, trigger: Trigger) {
  client.setQueryData<Trigger>(triggerKeys.detail(trigger.id), (old) => ({
    ...trigger,
    // A pause, resume or update answer has no `upcoming` when the API leaves it out; the detail read brings it.
    upcoming: trigger.upcoming.length > 0 || !old ? trigger.upcoming : trigger.enabled ? old.upcoming : [],
  }));
  client.setQueryData<TriggerList>(triggerKeys.list, (list) => list && replaceInList(list, trigger));
}

export function useSetTriggerEnabled() {
  const client = useQueryClient();
  return useMutation({
    mutationFn: ({ id, enabled }: { id: string; enabled: boolean }) => (enabled ? triggersApi.resume(id) : triggersApi.pause(id)),
    onSuccess: (trigger) => {
      storeTrigger(client, trigger);
      // Resuming recomputes the schedule: read the upcoming slots again.
      void client.invalidateQueries({ queryKey: triggerKeys.detail(trigger.id) });
    },
  });
}

export function useCreateTrigger() {
  const client = useQueryClient();
  return useMutation({
    mutationFn: (input: TriggerInput) => triggersApi.create(input),
    onSuccess: ({ trigger }) => {
      client.setQueryData(triggerKeys.detail(trigger.id), trigger);
      void client.invalidateQueries({ queryKey: triggerKeys.list });
    },
  });
}

export function useUpdateTrigger(id: string) {
  const client = useQueryClient();
  return useMutation({
    mutationFn: (input: TriggerInput) => triggersApi.update(id, input),
    onSuccess: (trigger) => {
      storeTrigger(client, trigger);
      void client.invalidateQueries({ queryKey: triggerKeys.detail(id) });
      void client.invalidateQueries({ queryKey: triggerKeys.list });
    },
  });
}

export function useDeleteTrigger() {
  const client = useQueryClient();
  return useMutation({
    mutationFn: (id: string) => triggersApi.remove(id),
    onSuccess: (_void, id) => {
      client.setQueryData<TriggerList>(triggerKeys.list, (list) => list && removeFromList(list, id));
      client.removeQueries({ queryKey: triggerKeys.detail(id) });
      client.removeQueries({ queryKey: triggerKeys.firings(id) });
      void client.invalidateQueries({ queryKey: triggerKeys.list });
    },
  });
}

export function useFireTrigger(id: string) {
  const client = useQueryClient();
  return useMutation({
    mutationFn: (params: Record<string, unknown> | null) => triggersApi.fire(id, params),
    onSuccess: (result) => {
      // The stream normally delivers the same row first; prepending is idempotent either way.
      client.setQueryData<FiringPages>(triggerKeys.firings(id), (data) => data && prependFiring(data, result.firing));
      void client.invalidateQueries({ queryKey: triggerKeys.runs(id) });
    },
  });
}

export function useRotateSecret(id: string) {
  const client = useQueryClient();
  return useMutation({
    mutationFn: () => triggersApi.rotateSecret(id),
    onSuccess: () => {
      void client.invalidateQueries({ queryKey: triggerKeys.detail(id) });
    },
  });
}
