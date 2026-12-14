import { keepPreviousData, useInfiniteQuery, useMutation, useQueries, useQuery, useQueryClient, type QueryClient } from '@tanstack/react-query';
import { liveFiringsFor, mergeLive, rememberLiveFiring } from '../features/triggers/liveFirings';
import { prependFiring, removeFromList, replaceInList, type FiringPages } from '../features/triggers/triggerView';
import { apiGet } from './client';
import { arr, obj, toRunSummary } from './normalize';
import { withTimeLimit } from './timeLimit';
import { fetchRun, keys } from './queries';
import type { Page, RunSummary } from './types';
import { triggersApi, type SecretResult, type Trigger, type TriggerInput, type TriggerList } from './triggers';

export const FIRINGS_PAGE_SIZE = 50;

export const triggerKeys = {
  list: ['triggers'] as const,
  details: ['trigger'] as const,
  detail: (id: string) => ['trigger', id] as const,
  firingsAll: ['trigger-firings'] as const,
  firings: (id: string) => ['trigger-firings', id] as const,
  deleted: (id: string) => ['trigger-deleted', id] as const,
  /** Under the runs key on purpose: the live run updates of every runs list reach these too. */
  runs: (id: string, page = 0) => ['runs', `trigger:${id}`, page] as const,
  runsAll: (id: string) => ['runs', `trigger:${id}`] as const,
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
  const client = useQueryClient();
  return useInfiniteQuery({
    queryKey: triggerKeys.firings(id),
    enabled: !!id,
    initialPageParam: null as number | null,
    queryFn: async ({ pageParam, signal }) => {
      const page = await triggersApi.firings(id, pageParam, FIRINGS_PAGE_SIZE, signal);
      // Rows that reached the stream while this read was in flight are newer than its answer.
      return pageParam === null ? mergeLive(page, liveFiringsFor(client, id)) : page;
    },
    getNextPageParam: (last) => last.nextBeforeId,
  });
}

export const TRIGGER_RUNS_PAGE_SIZE = 100;
/** Runs read one by one when the trigger's run pages do not hold them (pruned or reordered). */
const MAX_SINGLE_RUN_READS = 20;

async function triggerRunsPage(id: string, page: number, signal?: AbortSignal): Promise<Page<RunSummary>> {
  const q = new URLSearchParams({ trigger: id, page: String(page), size: String(TRIGGER_RUNS_PAGE_SIZE) });
  const o = obj(await withTimeLimit(signal, (s) => apiGet(`/runs?${q.toString()}`, s)));
  const items = arr(o.items).map(toRunSummary);
  return { items, page, size: items.length, total: typeof o.total === 'number' ? o.total : items.length };
}

/**
 * The live state of every run in the loaded history: as many pages of `GET /runs?trigger=` as
 * the loaded firings need, then single reads for any run those pages miss. All of them sit in
 * caches the stream already updates (runs lists and run details).
 */
export function useFiringRunStates(id: string, runIds: readonly string[]): Map<string, string> {
  const client = useQueryClient();
  const pages = Math.max(1, Math.ceil(runIds.length / TRIGGER_RUNS_PAGE_SIZE));
  const listed = useQueries({
    queries: Array.from({ length: pages }, (_, page) => ({
      queryKey: triggerKeys.runs(id, page),
      enabled: !!id && runIds.length > 0,
      queryFn: ({ signal }: { signal: AbortSignal }) => triggerRunsPage(id, page, signal),
    })),
  });
  const states = new Map<string, string>();
  for (const q of listed) for (const r of q.data?.items ?? []) states.set(r.id, r.state);
  const settled = listed.every((q) => !q.isPending);
  const missing = settled ? runIds.filter((r) => !states.has(r)).slice(0, MAX_SINGLE_RUN_READS) : [];
  const single = useQueries({
    queries: missing.map((runId) => ({
      queryKey: keys.run(runId),
      queryFn: ({ signal }: { signal: AbortSignal }) => fetchRun(client, runId, signal),
    })),
  });
  single.forEach((q, i) => {
    const runId = missing[i];
    if (runId && q.data) states.set(runId, q.data.state);
  });
  return states;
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

/**
 * Creates a trigger. A new webhook's secret goes straight to `onSecret` and is never the
 * mutation's result: TanStack Query keeps results (and variables) in its cache for minutes.
 */
export function useCreateTrigger() {
  const client = useQueryClient();
  return useMutation({
    mutationFn: async ({ input, onSecret }: { input: TriggerInput; onSecret: (secret: string) => void }): Promise<Trigger> => {
      const { trigger, secret } = await triggersApi.create(input);
      if (secret) onSecret(secret);
      return trigger;
    },
    onSuccess: (trigger) => {
      // The POST answer has no `upcoming`: let the detail page read the trigger itself.
      void client.invalidateQueries({ queryKey: triggerKeys.detail(trigger.id) });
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
      rememberLiveFiring(client, result.firing);
      // The stream normally delivers the same row first; prepending is idempotent either way.
      client.setQueryData<FiringPages>(triggerKeys.firings(id), (data) => data && prependFiring(data, result.firing));
      void client.invalidateQueries({ queryKey: triggerKeys.runsAll(id) });
    },
  });
}

/** Rotates a webhook secret; the new secret goes to `onSecret` only, never into the cache. */
export function useRotateSecret(id: string) {
  const client = useQueryClient();
  return useMutation({
    mutationFn: async (onSecret: (result: SecretResult) => void): Promise<Omit<SecretResult, 'secret'>> => {
      const result = await triggersApi.rotateSecret(id);
      onSecret(result);
      return { secretHint: result.secretHint, secretRevision: result.secretRevision, previousSecretValidUntil: result.previousSecretValidUntil };
    },
    onSuccess: () => {
      void client.invalidateQueries({ queryKey: triggerKeys.detail(id) });
    },
  });
}
