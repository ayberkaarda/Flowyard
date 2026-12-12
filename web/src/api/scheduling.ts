import { keepPreviousData, useMutation, useQuery, useQueryClient, type QueryClient } from '@tanstack/react-query';
import { assignPalette, type Palette } from '../features/scheduling/palette';
import { apiDelete, apiGet, apiPut } from './client';
import { arr, obj } from './normalize';

/** Fair scheduling between tenants (ADR 0010, "API"). */

export interface Lane {
  priority: number;
  available: number;
  capped: boolean;
}

export interface TenantView {
  tenant: string;
  weight: number;
  description: string | null;
  running: number;
  available: number;
  availableCapped: boolean;
  delayed: number;
  delayedCapped: boolean;
  oldestWaitMillis: number | null;
  fairSlots: number;
  fairShare: number;
  actualShare: number;
  /** Available per priority, highest first. */
  lanes: Lane[];
}

export interface Overview {
  /** Null before the first sample; tenants are then empty. */
  sampledAt: string | null;
  sampleAgeMillis: number | null;
  sampleIntervalMillis: number;
  readyCountCap: number;
  runningTotal: number;
  tenants: TenantView[];
  /** Client-side: the colour each tenant has, kept from one poll to the next (see palette.ts). */
  palette: Palette;
}

export interface SampleTenant {
  tenant: string;
  weight: number;
  running: number;
  available: number;
  delayed: number;
  oldestWaitMillis: number | null;
}

export interface Sample {
  ts: string;
  /** Milliseconds since the epoch, parsed once. */
  at: number;
  runningTotal: number;
  tenants: SampleTenant[];
}

export interface Series {
  sampleIntervalMillis: number;
  minutes: number;
  /** Oldest first. */
  samples: Sample[];
}

export interface TenantWeight {
  tenant: string;
  weight: number;
  description: string | null;
  createdAt: string | null;
  updatedAt: string | null;
}

const str = (v: unknown, fallback = ''): string => (typeof v === 'string' ? v : fallback);
const strOrNull = (v: unknown): string | null => (typeof v === 'string' && v !== '' ? v : null);
const num = (v: unknown, fallback = 0): number => (typeof v === 'number' && Number.isFinite(v) ? v : fallback);
const numOrNull = (v: unknown): number | null => (typeof v === 'number' && Number.isFinite(v) ? v : null);

export const DEFAULT_INTERVAL_MS = 5000;

function toLane(raw: unknown): Lane {
  const o = obj(raw);
  return { priority: num(o.priority, 5), available: num(o.available), capped: o.capped === true };
}

export function toTenantView(raw: unknown): TenantView {
  const o = obj(raw);
  return {
    tenant: str(o.tenant),
    weight: num(o.weight, 1),
    description: strOrNull(o.description),
    running: num(o.running),
    available: num(o.available),
    availableCapped: o.availableCapped === true,
    delayed: num(o.delayed),
    delayedCapped: o.delayedCapped === true,
    oldestWaitMillis: numOrNull(o.oldestWaitMillis),
    fairSlots: num(o.fairSlots),
    fairShare: num(o.fairShare),
    actualShare: num(o.actualShare),
    lanes: arr(o.lanes)
      .map(toLane)
      .sort((a, b) => b.priority - a.priority),
  };
}

export function toOverview(raw: unknown, previous: Palette | null = null): Overview {
  const o = obj(raw);
  const tenants = arr(o.tenants)
    .map(toTenantView)
    .filter((t) => t.tenant !== '');
  return {
    sampledAt: strOrNull(o.sampledAt),
    sampleAgeMillis: numOrNull(o.sampleAgeMillis),
    sampleIntervalMillis: num(o.sampleIntervalMillis, DEFAULT_INTERVAL_MS) || DEFAULT_INTERVAL_MS,
    readyCountCap: num(o.readyCountCap, 10000),
    runningTotal: num(o.runningTotal),
    tenants,
    palette: assignPalette(tenants, previous),
  };
}

export function toSeries(raw: unknown): Series {
  const o = obj(raw);
  const samples: Sample[] = [];
  for (const item of arr(o.samples)) {
    const s = obj(item);
    const ts = str(s.ts);
    const at = Date.parse(ts);
    if (!Number.isFinite(at)) continue;
    samples.push({
      ts,
      at,
      runningTotal: num(s.runningTotal),
      tenants: arr(s.tenants)
        .map((t): SampleTenant => {
          const to = obj(t);
          return {
            tenant: str(to.tenant),
            weight: num(to.weight, 1),
            running: num(to.running),
            available: num(to.available),
            delayed: num(to.delayed),
            oldestWaitMillis: numOrNull(to.oldestWaitMillis),
          };
        })
        .filter((t) => t.tenant !== ''),
    });
  }
  samples.sort((a, b) => a.at - b.at);
  return { sampleIntervalMillis: num(o.sampleIntervalMillis, DEFAULT_INTERVAL_MS) || DEFAULT_INTERVAL_MS, minutes: num(o.minutes, 60), samples };
}

export function toTenantWeight(raw: unknown): TenantWeight {
  const o = obj(raw);
  return {
    tenant: str(o.tenant),
    weight: num(o.weight, 1),
    description: strOrNull(o.description),
    createdAt: strOrNull(o.createdAt),
    updatedAt: strOrNull(o.updatedAt),
  };
}

export const schedulingKeys = {
  all: ['scheduling'] as const,
  overview: ['scheduling', 'overview'] as const,
  samples: (minutes: number) => ['scheduling', 'samples', minutes] as const,
  samplesAll: ['scheduling', 'samples'] as const,
  tenants: ['scheduling', 'tenants'] as const,
};

const tenantPath = (tenant: string) => `/scheduling/tenants/${encodeURIComponent(tenant)}`;

/**
 * GET /scheduling. The Scheduling page polls it every 5 s while the tab is visible (React Query
 * pauses intervals in a hidden tab); elsewhere it is read once in a while for the tenant colours.
 */
export function useSchedulingOverview(options: { poll?: boolean } = {}) {
  const client = useQueryClient();
  return useQuery({
    queryKey: schedulingKeys.overview,
    queryFn: async ({ signal }) => toOverview(await apiGet('/scheduling', signal), client.getQueryData<Overview>(schedulingKeys.overview)?.palette ?? null),
    refetchInterval: options.poll ? (query) => query.state.data?.sampleIntervalMillis ?? DEFAULT_INTERVAL_MS : false,
    staleTime: options.poll ? 0 : 30_000,
    // Elsewhere the colours are a nicety: an API without scheduling leaves every tenant grey.
    ...(options.poll ? {} : { retry: false }),
  });
}

/** GET /scheduling/samples. Re-read every two sample intervals while the page is open. */
export function useSchedulingSamples(minutes: number) {
  return useQuery({
    queryKey: schedulingKeys.samples(minutes),
    queryFn: async ({ signal }) => toSeries(await apiGet(`/scheduling/samples?minutes=${String(minutes)}`, signal)),
    placeholderData: keepPreviousData,
    refetchInterval: (query) => 2 * (query.state.data?.sampleIntervalMillis ?? DEFAULT_INTERVAL_MS),
  });
}

/** GET /scheduling/tenants: the weight rows, including tenants without work. */
export function useTenantWeights(enabled = true) {
  return useQuery({
    queryKey: schedulingKeys.tenants,
    enabled,
    queryFn: async ({ signal }) =>
      arr(obj(await apiGet('/scheduling/tenants', signal)).items)
        .map(toTenantWeight)
        .filter((t) => t.tenant !== ''),
    staleTime: 30_000,
    retry: false,
  });
}

/** Folds a weight into the cached overview and rows at once; the next poll confirms it. */
export function applyWeight(client: QueryClient, tenant: string, weight: number, description?: string | null) {
  // Keep the time the sample was read: the page derives the sample's age from it.
  const updatedAt = client.getQueryState(schedulingKeys.overview)?.dataUpdatedAt;
  client.setQueryData<Overview>(
    schedulingKeys.overview,
    (o) =>
      o && {
        ...o,
        tenants: o.tenants.map((t) => (t.tenant === tenant ? { ...t, weight, description: description === undefined ? t.description : description } : t)),
      },
    { updatedAt },
  );
}

export function useSetWeight() {
  const client = useQueryClient();
  return useMutation({
    mutationFn: async (input: { tenant: string; weight: number; description?: string | null }) => {
      const body: Record<string, unknown> = { weight: input.weight };
      if (input.description) body.description = input.description;
      return toTenantWeight(await apiPut(tenantPath(input.tenant), body));
    },
    onSuccess: (row) => {
      applyWeight(client, row.tenant, row.weight, row.description);
      client.setQueryData<TenantWeight[]>(schedulingKeys.tenants, (rows) =>
        rows && [...rows.filter((r) => r.tenant !== row.tenant), row].sort((a, b) => a.tenant.localeCompare(b.tenant)),
      );
      void client.invalidateQueries({ queryKey: schedulingKeys.all });
    },
  });
}

export function useRemoveWeight() {
  const client = useQueryClient();
  return useMutation({
    mutationFn: async (tenant: string) => {
      await apiDelete(tenantPath(tenant));
      return tenant;
    },
    onSuccess: (tenant) => {
      applyWeight(client, tenant, 1, null);
      client.setQueryData<TenantWeight[]>(schedulingKeys.tenants, (rows) => rows?.filter((r) => r.tenant !== tenant));
      void client.invalidateQueries({ queryKey: schedulingKeys.all });
    },
  });
}

/** A tenant.changed event: the weight applies at once, then the overview and rows are read again. */
export function dispatchTenantChanged(client: QueryClient, event: { tenant: string; weight: number; change: string }) {
  applyWeight(client, event.tenant, event.weight, event.change === 'deleted' ? null : undefined);
  void client.invalidateQueries({ queryKey: schedulingKeys.overview });
  void client.invalidateQueries({ queryKey: schedulingKeys.tenants });
}
