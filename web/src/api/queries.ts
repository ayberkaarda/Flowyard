import { keepPreviousData, useMutation, useQuery, useQueryClient, type QueryClient } from '@tanstack/react-query';
import { mergeLogLines, mergeRunSnapshot } from '../events/merge';
import { apiGet, apiGetText, apiPost, apiPostRaw, apiPostRawText } from './client';
import { rawMember } from './rawJson';
import { arr, obj, toLogPage, toRunDetail, toRunSummary, toTaskDetail } from './normalize';
import { RUN_READ_TIMEOUT_MS, withTimeLimit } from './timeLimit';
import type {
  DeadLetter,
  LogLine,
  Page,
  RequeueResult,
  RunDetail,
  RunSummary,
  DryRunResult,
  WorkflowDetail,
  WorkflowSummary,
  WorkflowVersion,
} from './types';

export const RUNS_PAGE_SIZE = 50;
export const LOG_PAGE_SIZE = 500;

export const keys = {
  runs: (workflow: string | null, page: number, tenant: string | null = null) => ['runs', workflow ?? '', page, tenant ?? ''] as const,
  runsAll: ['runs'] as const,
  runAll: ['run'] as const,
  run: (id: string) => ['run', id] as const,
  task: (id: string) => ['task', id] as const,
  taskLogs: (id: string) => ['task-logs', id] as const,
  workflows: ['workflows'] as const,
  workflow: (name: string) => ['workflow', name] as const,
  workflowVersion: (name: string, version: number) => ['workflow-version', name, version] as const,
  dlq: ['dlq'] as const,
};

function page<T>(raw: unknown, map: (item: unknown) => T): Page<T> {
  const o = obj(raw);
  const items = arr(o.items).map(map);
  return {
    items,
    page: typeof o.page === 'number' ? o.page : 0,
    size: typeof o.size === 'number' ? o.size : items.length,
    total: typeof o.total === 'number' ? o.total : items.length,
  };
}

export function useRuns(workflow: string | null, pageNo = 0, tenant: string | null = null) {
  return useQuery({
    queryKey: keys.runs(workflow, pageNo, tenant),
    // Paging keeps the rows on screen; another workflow or tenant must not show the old filter's runs.
    placeholderData: (previous: Page<RunSummary> | undefined, previousQuery) => {
      const key = previousQuery?.queryKey;
      return key && key[1] === (workflow ?? '') && key[3] === (tenant ?? '') ? keepPreviousData(previous) : undefined;
    },
    queryFn: async ({ signal }) => {
      const query = new URLSearchParams({ page: String(pageNo), size: String(RUNS_PAGE_SIZE) });
      if (workflow) query.set('workflow', workflow);
      if (tenant) query.set('tenant', tenant);
      return page<RunSummary>(await withTimeLimit(signal, (s) => apiGet(`/runs?${query.toString()}`, s)), toRunSummary);
    },
  });
}

export async function fetchRun(client: QueryClient, id: string, signal?: AbortSignal): Promise<RunDetail> {
  const fresh = toRunDetail(await withTimeLimit(signal, (s) => apiGet(`/runs/${encodeURIComponent(id)}`, s), RUN_READ_TIMEOUT_MS));
  return mergeRunSnapshot(client.getQueryData<RunDetail>(keys.run(id)), fresh);
}

export function useRun(id: string) {
  const client = useQueryClient();
  return useQuery({ queryKey: keys.run(id), queryFn: ({ signal }) => fetchRun(client, id, signal) });
}

export function useTask(id: string | null) {
  return useQuery({
    queryKey: keys.task(id ?? ''),
    enabled: !!id,
    queryFn: async ({ signal }) => toTaskDetail(await withTimeLimit(signal, (s) => apiGet(`/tasks/${encodeURIComponent(id ?? '')}`, s))),
  });
}

/** Reads every stored line by paging forward, then folds in anything the stream delivered meanwhile. */
export async function fetchAllLogs(client: QueryClient, taskId: string, signal?: AbortSignal): Promise<LogLine[]> {
  let afterId = 0;
  let lines: LogLine[] = [];
  for (let pageNo = 0; pageNo < 40; pageNo++) {
    const q = new URLSearchParams({ afterId: String(afterId), limit: String(LOG_PAGE_SIZE) });
    const result = toLogPage(await withTimeLimit(signal, (s) => apiGet(`/tasks/${encodeURIComponent(taskId)}/logs?${q.toString()}`, s)));
    lines = mergeLogLines(lines, result.items);
    const next = result.nextAfterId;
    if (next === null || next <= afterId || result.items.length < LOG_PAGE_SIZE) break;
    afterId = next;
  }
  return mergeLogLines(client.getQueryData<LogLine[]>(keys.taskLogs(taskId)), lines);
}

export function useTaskLogs(taskId: string | null) {
  const client = useQueryClient();
  return useQuery({
    queryKey: keys.taskLogs(taskId ?? ''),
    enabled: !!taskId,
    queryFn: ({ signal }) => fetchAllLogs(client, taskId ?? '', signal),
  });
}

export function useWorkflows() {
  return useQuery({
    queryKey: keys.workflows,
    queryFn: async ({ signal }) =>
      arr(obj(await apiGet('/workflows', signal)).items).map((raw): WorkflowSummary => {
        const o = obj(raw);
        return {
          name: typeof o.name === 'string' ? o.name : '',
          latestVersion: typeof o.latestVersion === 'number' ? o.latestVersion : 1,
          versionCount: typeof o.versionCount === 'number' ? o.versionCount : 1,
          updatedAt: typeof o.updatedAt === 'string' ? o.updatedAt : null,
        };
      }),
  });
}

export function useWorkflow(name: string | null) {
  return useQuery({
    queryKey: keys.workflow(name ?? ''),
    enabled: !!name,
    queryFn: async ({ signal }) => {
      // The text is kept so the definition can be shown and exported with its exact numbers.
      const text = await apiGetText(`/workflows/${encodeURIComponent(name ?? '')}`, signal);
      const detail = JSON.parse(text) as WorkflowDetail;
      const latest = rawMember(text, 'latest');
      return { ...detail, latest: { ...detail.latest, definitionText: latest === null ? null : rawMember(latest, 'definition') } };
    },
  });
}

export function useWorkflowVersion(name: string | null, version: number | null) {
  return useQuery({
    queryKey: keys.workflowVersion(name ?? '', version ?? 0),
    enabled: !!name && version !== null,
    queryFn: async ({ signal }) => {
      const text = await apiGetText(`/workflows/${encodeURIComponent(name ?? '')}/versions/${String(version)}`, signal);
      return { ...(JSON.parse(text) as WorkflowVersion), definitionText: rawMember(text, 'definition') };
    },
  });
}

export function useDeadLetters() {
  return useQuery({
    queryKey: keys.dlq,
    queryFn: async ({ signal }) => page<DeadLetter>(await withTimeLimit(signal, (s) => apiGet('/dlq?page=0&size=100', s)), (raw) => raw as DeadLetter),
  });
}

export function useStartRun() {
  const client = useQueryClient();
  return useMutation({
    mutationFn: async (input: { workflow: string; version?: number; tenant?: string | null; priority?: number | null }) => {
      // Tenant and priority are sent only when chosen: left out, the definition's (or the default) apply.
      const body: Record<string, unknown> = {};
      if (input.version) body.version = input.version;
      if (input.tenant) body.tenant = input.tenant;
      if (input.priority !== undefined && input.priority !== null) body.priority = input.priority;
      return toRunDetail(await apiPost(`/workflows/${encodeURIComponent(input.workflow)}/runs`, body));
    },
    onSuccess: (run) => {
      client.setQueryData(keys.run(run.id), run);
      void client.invalidateQueries({ queryKey: keys.runsAll });
    },
  });
}

/** The run payload a cancel answers with, folded into the cached run without losing its graph. */
function applyCancelled(previous: RunDetail | undefined, fresh: RunDetail): RunDetail | undefined {
  if (fresh.tasks.length > 0) return mergeRunSnapshot(previous, fresh);
  if (!previous) return previous;
  return { ...previous, state: fresh.state || 'CANCELLED', finishedAt: fresh.finishedAt ?? previous.finishedAt };
}

/** POST /runs/{id}/cancel: 200 with the cancelled run, 409 when the run had already finished. */
export function useCancelRun() {
  const client = useQueryClient();
  return useMutation({
    mutationFn: async (runId: string) => toRunDetail(await apiPost(`/runs/${encodeURIComponent(runId)}/cancel`)),
    onSuccess: (run, runId) => {
      client.setQueryData<RunDetail>(keys.run(runId), (previous) => applyCancelled(previous, { ...run, id: run.id || runId }));
      void client.invalidateQueries({ queryKey: keys.run(runId) });
      void client.invalidateQueries({ queryKey: keys.runsAll });
    },
    onError: (_error, runId) => {
      // A 409 means the run finished meanwhile: show what it ended as.
      void client.invalidateQueries({ queryKey: keys.run(runId) });
    },
  });
}

export function useRequeue() {
  const client = useQueryClient();
  return useMutation({
    mutationFn: async (taskId: string) => {
      const o = obj(await apiPost(`/dlq/${encodeURIComponent(taskId)}/requeue`));
      return o as unknown as RequeueResult;
    },
    onSuccess: (result) => {
      void client.invalidateQueries({ queryKey: keys.dlq });
      void client.invalidateQueries({ queryKey: keys.run(result.runId) });
      void client.invalidateQueries({ queryKey: keys.runsAll });
    },
  });
}

export function useRegisterWorkflow() {
  const client = useQueryClient();
  return useMutation({
    mutationFn: async (json: string) => (await apiPostRaw('/workflows', json)) as WorkflowVersion,
    onSuccess: (wf) => {
      void client.invalidateQueries({ queryKey: keys.workflows });
      void client.invalidateQueries({ queryKey: keys.workflow(wf.name) });
    },
  });
}

/** Asks the API what registering `json` would do, without registering it (`POST /workflows?dryRun=true`). */
export function useCheckWorkflow() {
  return useMutation({
    mutationFn: async (json: string): Promise<DryRunResult> => {
      const text = await apiPostRawText('/workflows?dryRun=true', json);
      const o = obj(JSON.parse(text) as unknown);
      const outcome = o.outcome === 'new-workflow' || o.outcome === 'unchanged' ? o.outcome : 'new-version';
      return {
        name: typeof o.name === 'string' ? o.name : '',
        outcome,
        version: typeof o.version === 'number' ? o.version : 1,
        definitionText: rawMember(text, 'definition'),
      };
    },
  });
}
