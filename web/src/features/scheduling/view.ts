import type { Overview, Sample, TenantView, TenantWeight } from '../../api/scheduling';
import { clock } from '../../domain/format';
import { rankTenants } from './palette';

/** A tenant is "waiting" when its oldest task waited longer than this while it holds less than its fair share. */
export const WAITING_AFTER_MS = 10_000;
/** The sample is called stale once it is older than this many sampling intervals. */
export const STALE_INTERVALS = 3;
/** Tenant keys: the workflow-name rule (letters, digits, . _ -; up to 100 characters). */
export const TENANT_PATTERN = /^[A-Za-z0-9][A-Za-z0-9._-]{0,99}$/;
export const MIN_WEIGHT = 1;
export const MAX_WEIGHT = 100;
export const MIN_PRIORITY = 0;
export const MAX_PRIORITY = 9;
export const DEFAULT_PRIORITY = 5;

export const WEIGHT_RULE = 'A weight is a whole number from 1 to 100.';
export const TENANT_RULE = 'Letters, digits, . _ or -, starting with a letter or digit; up to 100 characters.';

/** The weight typed in a field, or null when it is not a whole number from 1 to 100. */
export function parseWeight(text: string): number | null {
  const t = text.trim();
  if (!/^\d{1,3}$/.test(t)) return null;
  const n = Number(t);
  return n >= MIN_WEIGHT && n <= MAX_WEIGHT ? n : null;
}

export function validTenant(text: string): boolean {
  return TENANT_PATTERN.test(text);
}

/**
 * Below its fair share in whole slots: a tenant cannot hold 7.1 tasks, so 7 of 7.1 is its share,
 * 6 of 7.1 is not.
 */
export function belowFairShare(t: { running: number; fairSlots: number }): boolean {
  return t.running < Math.floor(t.fairSlots + 1e-9);
}

/** The starvation signal: an old task while the tenant holds less than its fair share. */
export function isWaiting(t: { running: number; fairSlots: number; oldestWaitMillis: number | null }): boolean {
  return t.oldestWaitMillis !== null && t.oldestWaitMillis > WAITING_AFTER_MS && belowFairShare(t);
}

/** Over its share with a backlog: old work is expected there, not a sign of starvation. */
export function aboveFairShare(t: { running: number; fairSlots: number; oldestWaitMillis: number | null }): boolean {
  return t.oldestWaitMillis !== null && t.oldestWaitMillis > WAITING_AFTER_MS && t.running > Math.ceil(t.fairSlots - 1e-9);
}

/** Running, ready, or waiting out a retry backoff: a tenant with only delayed tasks still has work. */
export function hasWork(t: { running: number; available: number; delayed?: number }): boolean {
  return t.running + t.available + (t.delayed ?? 0) > 0;
}

/** "10,000+" for a count at its cap. */
export function formatCount(n: number, capped = false): string {
  return `${n.toLocaleString('en-US')}${capped ? '+' : ''}`;
}

/** 0.4 s, 12 s, 50 min, 2 h 05 min. */
export function formatWait(ms: number | null): string {
  if (ms === null || !Number.isFinite(ms) || ms < 0) return '—';
  if (ms < 10_000) return `${(ms / 1000).toFixed(1)} s`;
  const s = Math.floor(ms / 1000);
  if (s < 60) return `${s} s`;
  const min = Math.floor(s / 60);
  if (min < 60) return `${min} min`;
  return `${Math.floor(min / 60)} h ${String(min % 60).padStart(2, '0')} min`;
}

/** "3 s", "2 min 10 s". */
export function formatAge(ms: number): string {
  const s = Math.max(0, Math.floor(ms / 1000));
  if (s < 60) return `${s} s`;
  const min = Math.floor(s / 60);
  if (min < 60) return `${min} min ${s % 60} s`;
  return `${Math.floor(min / 60)} h ${min % 60} min`;
}

/** Fair slots: one decimal, without a trailing .0 (28.4, 7). */
export function formatSlots(n: number): string {
  const r = Math.round(n * 10) / 10;
  return Number.isInteger(r) ? String(r) : r.toFixed(1);
}

/** How old the shown sample is now: its age when it was read, plus the time since. */
export function sampleAge(overview: Pick<Overview, 'sampleAgeMillis' | 'sampledAt'>, fetchedAt: number, now: number): number | null {
  if (overview.sampledAt === null || overview.sampleAgeMillis === null) return null;
  return overview.sampleAgeMillis + Math.max(0, now - fetchedAt);
}

export function isStale(ageMillis: number | null, intervalMillis: number): boolean {
  return ageMillis !== null && ageMillis > STALE_INTERVALS * intervalMillis;
}

export interface WeightChange {
  tenant: string;
  from: number;
  to: number;
  /** The first sample with the new weight. */
  at: number;
}

/** The latest weight change of every tenant inside the series. */
export function weightChanges(samples: readonly Sample[]): Map<string, WeightChange> {
  const out = new Map<string, WeightChange>();
  const last = new Map<string, number>();
  for (const s of samples) {
    for (const t of s.tenants) {
      const before = last.get(t.tenant);
      if (before !== undefined && before !== t.weight) out.set(t.tenant, { tenant: t.tenant, from: before, to: t.weight, at: s.at });
      last.set(t.tenant, t.weight);
    }
  }
  return out;
}

export interface TenantRow {
  tenant: string;
  weight: number;
  description: string | null;
  /** Null for a tenant that only has a weight row (no work in the sample). */
  view: TenantView | null;
  waiting: boolean;
  above: boolean;
  idle: boolean;
  /** A scheduling_tenant row exists (the weight can be removed). */
  stored: boolean;
}

/**
 * The table: tenants of the sample, busiest first, then tenants that only have a stored weight.
 * A stored weight newer than the sample wins (an edit shows before the next sample).
 */
export function tenantRows(overview: Overview | undefined, weights: readonly TenantWeight[] | undefined): TenantRow[] {
  const stored = new Map((weights ?? []).map((w) => [w.tenant, w]));
  const seen = new Set<string>();
  const rows: TenantRow[] = [];
  for (const t of rankTenants(overview?.tenants ?? [])) {
    seen.add(t.tenant);
    const row = stored.get(t.tenant);
    rows.push({
      tenant: t.tenant,
      weight: t.weight,
      description: t.description ?? row?.description ?? null,
      view: t,
      waiting: isWaiting(t),
      above: aboveFairShare(t),
      idle: !hasWork(t),
      stored: !!row,
    });
  }
  for (const w of [...stored.values()].sort((a, b) => a.tenant.localeCompare(b.tenant))) {
    if (seen.has(w.tenant)) continue;
    rows.push({ tenant: w.tenant, weight: w.weight, description: w.description, view: null, waiting: false, above: false, idle: true, stored: true });
  }
  return rows;
}

/** The bar's full width: the largest share shown, rounded up to a quarter. */
export function shareScale(tenants: readonly { actualShare: number; fairShare: number }[]): number {
  const max = Math.max(0, ...tenants.map((t) => Math.max(t.actualShare, t.fairShare)));
  return Math.min(1, Math.max(0.25, Math.ceil(max * 4 - 1e-9) / 4));
}

/** One sentence over the chart about the selected tenant. */
export function chartHeadline(row: TenantRow | undefined, change: WeightChange | undefined): string {
  if (!row?.view) return row ? `${row.tenant} has no work right now.` : 'Running tasks per tenant.';
  const t = row.view;
  const prefix = change ? `${row.tenant}'s weight went from ${change.from} to ${change.to} at ${clock(change.at).slice(0, 5)}; ` : '';
  let rest: string;
  if (t.running === 0 && t.available === 0) {
    rest = t.delayed > 0 ? `${row.tenant}'s tasks are all delayed, waiting out a retry backoff.` : `${row.tenant} has no work right now.`;
  }
  else if (row.waiting) rest = `${row.tenant} is waiting below its fair share.`;
  else if (t.running > Math.ceil(t.fairSlots - 1e-9)) rest = `${row.tenant} holds more than its fair share and gives slots back as its tasks finish.`;
  else if (belowFairShare(t)) rest = `${row.tenant} is below its fair share and takes the next free slots.`;
  else rest = `${row.tenant} holds its fair share.`;
  return prefix + rest;
}

/** Tasks not finished yet, from a run's task counts. */
export function tasksLeft(counts: Record<string, number>): number {
  let left = 0;
  for (const [state, n] of Object.entries(counts)) {
    if (state !== 'SUCCEEDED' && state !== 'DEAD' && state !== 'CANCELLED' && state !== 'UPSTREAM_FAILED') left += n;
  }
  return left;
}
