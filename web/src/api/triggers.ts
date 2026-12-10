import { apiDelete, apiGet, apiPost, apiPut } from './client';
import { arr, obj } from './normalize';

/** Cron schedules and signed webhooks that start runs (ADR 0008, "Contract"). */
export type TriggerKind = 'CRON' | 'WEBHOOK';
export type MissedRunPolicy = 'SKIP' | 'RUN_ONCE' | 'RUN_ALL';
export type FiringSource = 'SCHEDULE' | 'CATCH_UP' | 'MANUAL' | 'WEBHOOK';
export type FiringOutcome = 'STARTED' | 'SKIPPED' | 'FAILED';

export interface CronSpec {
  /** As entered, for display. */
  expression: string;
  /** The 6-field form the engine uses. */
  normalized: string;
  timezone: string;
  missedRunPolicy: MissedRunPolicy;
  catchUpLimit: number;
  /** Null: the expression never fires again. A paused trigger keeps its last value. */
  nextFireAt: string | null;
}

export interface WebhookSpec {
  /** "/hooks/{id}"; the dashboard reaches it under /api. */
  path: string;
  /** False when this deployment has webhooks off (anonymous mode or no secret key). */
  available: boolean;
  /** False when the stored secret was wrapped with a key this API no longer has. */
  secretReadable: boolean;
  bodyParam: string | null;
  mappings: Record<string, string>;
  rateLimitPerMinute: number;
  secretHint: string | null;
  secretRevision: number;
  secretRotatedAt: string | null;
  previousSecretValidUntil: string | null;
}

export interface Firing {
  id: number;
  triggerId: string;
  source: FiringSource;
  /** The cron slot; null for manual and webhook firings. */
  scheduledFor: string | null;
  firedAt: string;
  outcome: FiringOutcome;
  /** Null for STARTED; "missed", "catch-up limit", "backlog too large" or the run creation error. */
  reason: string | null;
  runId: string | null;
  missedCount: number | null;
  /** The count stopped at its cap: "or more". */
  missedCountCapped: boolean;
  leaderEpoch: number | null;
}

export interface Trigger {
  id: string;
  name: string;
  kind: TriggerKind;
  enabled: boolean;
  description: string | null;
  /** version null: the latest version at fire time. */
  workflow: { name: string; version: number | null };
  params: Record<string, unknown>;
  /** Overrides for every run the trigger starts (ADR 0010); null: the definition's. */
  tenant: string | null;
  priority: number | null;
  cron: CronSpec | null;
  webhook: WebhookSpec | null;
  lastFiring: Firing | null;
  createdAt: string;
  updatedAt: string;
  /** GET /triggers/{id} only: the next slots from now (empty for webhooks and paused triggers). */
  upcoming: string[];
}

export interface TriggerList {
  items: Trigger[];
  /** An API that says so outright; null when only the listed webhooks can tell. */
  webhooksAvailable: boolean | null;
}

export interface FiringPage {
  items: Firing[];
  nextBeforeId: number | null;
}

export interface CronInput {
  expression: string;
  timezone: string;
  missedRunPolicy: MissedRunPolicy;
  catchUpLimit: number;
}

export interface WebhookInput {
  bodyParam: string | null;
  mappings: Record<string, string>;
  rateLimitPerMinute: number;
}

export interface TriggerInput {
  name: string;
  kind: TriggerKind;
  enabled: boolean;
  description: string | null;
  workflow: { name: string; version: number | null };
  params: Record<string, unknown>;
  /** Null: the definition's (or the default) applies. */
  tenant: string | null;
  priority: number | null;
  cron?: CronInput;
  webhook?: WebhookInput;
}

export interface CronPreview {
  normalized: string;
  minIntervalSeconds: number | null;
  nextFireTimes: string[];
}

export interface FireResult {
  firing: Firing;
  run: { id: string; state: string } | null;
}

export interface SecretResult {
  secret: string;
  secretHint: string | null;
  secretRevision: number;
  previousSecretValidUntil: string | null;
}

export interface CreatedTrigger {
  trigger: Trigger;
  /** Only for a new webhook, and only in this answer. */
  secret: string | null;
}

const str = (v: unknown, fallback = ''): string => (typeof v === 'string' ? v : fallback);
const strOrNull = (v: unknown): string | null => (typeof v === 'string' && v !== '' ? v : null);
const int = (v: unknown): number | null => (typeof v === 'number' && Number.isInteger(v) ? v : null);

export function isTriggerKind(v: unknown): v is TriggerKind {
  return v === 'CRON' || v === 'WEBHOOK';
}

export function isPolicy(v: unknown): v is MissedRunPolicy {
  return v === 'SKIP' || v === 'RUN_ONCE' || v === 'RUN_ALL';
}

export function isSource(v: unknown): v is FiringSource {
  return v === 'SCHEDULE' || v === 'CATCH_UP' || v === 'MANUAL' || v === 'WEBHOOK';
}

export function isOutcome(v: unknown): v is FiringOutcome {
  return v === 'STARTED' || v === 'SKIPPED' || v === 'FAILED';
}

/** A prototype-free copy, so names such as `__proto__` or `constructor` stay plain keys. */
function stringMap(v: unknown): Record<string, string> {
  const out = Object.create(null) as Record<string, string>;
  for (const [k, val] of Object.entries(obj(v))) if (typeof val === 'string') out[k] = val;
  return out;
}

/** One firing, from the API object or from a trigger.fired event (which names its id `firingId`). */
export function toFiring(raw: unknown, triggerId = ''): Firing | null {
  const o = obj(raw);
  const id = int(o.id) ?? int(o.firingId);
  if (id === null || !isSource(o.source) || !isOutcome(o.outcome)) return null;
  const missed = int(o.missedCount);
  return {
    id,
    triggerId: str(o.triggerId, triggerId),
    source: o.source,
    scheduledFor: strOrNull(o.scheduledFor),
    firedAt: str(o.firedAt) || str(o.ts),
    outcome: o.outcome,
    reason: strOrNull(o.reason),
    runId: strOrNull(o.runId),
    missedCount: missed !== null && missed > 0 ? missed : null,
    missedCountCapped: o.missedCountCapped === true,
    leaderEpoch: int(o.leaderEpoch),
  };
}

function toCron(raw: unknown): CronSpec | null {
  const o = obj(raw);
  const expression = str(o.expression);
  if (!expression) return null;
  return {
    expression,
    normalized: str(o.normalized, expression),
    timezone: str(o.timezone, 'UTC'),
    missedRunPolicy: isPolicy(o.missedRunPolicy) ? o.missedRunPolicy : 'RUN_ONCE',
    catchUpLimit: int(o.catchUpLimit) ?? 10,
    nextFireAt: strOrNull(o.nextFireAt),
  };
}

function toWebhook(raw: unknown, id: string): WebhookSpec | null {
  if (raw === null || raw === undefined) return null;
  const o = obj(raw);
  return {
    path: str(o.path, `/hooks/${id}`),
    available: o.available !== false,
    secretReadable: o.secretReadable !== false,
    bodyParam: o.bodyParam === null ? null : str(o.bodyParam, 'payload') || null,
    mappings: stringMap(o.mappings),
    rateLimitPerMinute: int(o.rateLimitPerMinute) ?? 60,
    secretHint: strOrNull(o.secretHint),
    secretRevision: int(o.secretRevision) ?? 0,
    secretRotatedAt: strOrNull(o.secretRotatedAt),
    previousSecretValidUntil: strOrNull(o.previousSecretValidUntil),
  };
}

export function toTrigger(raw: unknown): Trigger {
  const o = obj(raw);
  const id = str(o.id);
  const kind: TriggerKind = isTriggerKind(o.kind) ? o.kind : o.webhook ? 'WEBHOOK' : 'CRON';
  const wf = obj(o.workflow);
  return {
    id,
    name: str(o.name),
    kind,
    enabled: o.enabled !== false,
    description: strOrNull(o.description),
    workflow: { name: str(wf.name), version: int(wf.version) },
    params: obj(o.params),
    tenant: strOrNull(o.tenant),
    priority: (() => {
      const p = int(o.priority);
      return p !== null && p >= 0 && p <= 9 ? p : null;
    })(),
    cron: kind === 'CRON' ? toCron(o.cron) : null,
    webhook: kind === 'WEBHOOK' ? toWebhook(o.webhook ?? {}, id) : null,
    lastFiring: o.lastFiring ? toFiring(o.lastFiring, id) : null,
    createdAt: str(o.createdAt),
    updatedAt: str(o.updatedAt),
    upcoming: arr(o.upcoming).filter((t): t is string => typeof t === 'string'),
  };
}

export function toTriggerList(raw: unknown): TriggerList {
  const o = obj(raw);
  const items = arr(o.items)
    .map(toTrigger)
    .filter((t) => t.id !== '')
    .sort((a, b) => a.name.localeCompare(b.name));
  const flag = o.webhooksAvailable ?? obj(o.webhooks).available;
  return { items, webhooksAvailable: typeof flag === 'boolean' ? flag : null };
}

export function toFiringPage(raw: unknown, triggerId: string): FiringPage {
  const o = obj(raw);
  const items = arr(o.items)
    .map((f) => toFiring(f, triggerId))
    .filter((f): f is Firing => f !== null);
  return { items, nextBeforeId: int(o.nextBeforeId) };
}

export function toPreview(raw: unknown): CronPreview {
  const o = obj(raw);
  const min = o.minIntervalSeconds;
  return {
    normalized: str(o.normalized),
    minIntervalSeconds: typeof min === 'number' && Number.isFinite(min) ? min : null,
    nextFireTimes: arr(o.nextFireTimes).filter((t): t is string => typeof t === 'string'),
  };
}

export function toFireResult(raw: unknown, triggerId: string): FireResult | null {
  const o = obj(raw);
  const firing = toFiring(o.firing, triggerId);
  if (!firing) return null;
  const run = obj(o.run);
  const runId = strOrNull(run.id);
  return { firing, run: runId ? { id: runId, state: str(run.state, 'RUNNING') } : null };
}

export function toSecretResult(raw: unknown): SecretResult | null {
  const o = obj(raw);
  const secret = strOrNull(o.secret);
  if (!secret) return null;
  return {
    secret,
    secretHint: strOrNull(o.secretHint),
    secretRevision: int(o.secretRevision) ?? 0,
    previousSecretValidUntil: strOrNull(o.previousSecretValidUntil),
  };
}

const path = (id: string) => `/triggers/${encodeURIComponent(id)}`;

export const triggersApi = {
  list: async (signal?: AbortSignal) => toTriggerList(await apiGet('/triggers', signal)),
  get: async (id: string, signal?: AbortSignal) => toTrigger(await apiGet(path(id), signal)),
  firings: async (id: string, beforeId: number | null, limit: number, signal?: AbortSignal) => {
    const q = new URLSearchParams({ limit: String(limit) });
    if (beforeId !== null) q.set('beforeId', String(beforeId));
    return toFiringPage(await apiGet(`${path(id)}/firings?${q.toString()}`, signal), id);
  },
  create: async (input: TriggerInput): Promise<CreatedTrigger> => {
    const raw = await apiPost('/triggers', input);
    return { trigger: toTrigger(raw), secret: strOrNull(obj(raw).secret) };
  },
  update: async (id: string, input: TriggerInput) => toTrigger(await apiPut(path(id), input)),
  remove: async (id: string) => {
    await apiDelete(path(id));
  },
  pause: async (id: string) => toTrigger(await apiPost(`${path(id)}/pause`)),
  resume: async (id: string) => toTrigger(await apiPost(`${path(id)}/resume`)),
  fire: async (id: string, params: Record<string, unknown> | null) => {
    const result = toFireResult(await apiPost(`${path(id)}/fire`, params ? { params } : {}), id);
    if (!result) throw new Error('The API answered without a firing.');
    return result;
  },
  rotateSecret: async (id: string) => {
    const result = toSecretResult(await apiPost(`${path(id)}/secret`));
    if (!result) throw new Error('The API answered without a secret.');
    return result;
  },
  preview: async (expression: string, timezone: string, count = 5) =>
    toPreview(await apiPost('/triggers/preview', { expression, timezone, count })),
};
