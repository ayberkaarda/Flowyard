import { ApiError } from '../../api/client';
import type { MissedRunPolicy, Trigger, TriggerInput, TriggerKind } from '../../api/triggers';
import { priorityOf, tenantFieldError } from '../scheduling/resolve';

/** The create/edit form as the user types it; everything is text until it is checked. */
export interface FormState {
  kind: TriggerKind;
  name: string;
  description: string;
  workflow: string;
  /** '' = the latest version at fire time. */
  version: string;
  params: string;
  /** '' = the definition's tenant. */
  tenant: string;
  /** '' = the definition's priority, else '0' to '9'. */
  priority: string;
  enabled: boolean;
  expression: string;
  timezone: string;
  policy: MissedRunPolicy;
  catchUpLimit: string;
  bodyParam: string;
  mappings: { param: string; pointer: string }[];
  rateLimit: string;
}

export type Field =
  | 'kind'
  | 'name'
  | 'description'
  | 'workflow'
  | 'version'
  | 'params'
  | 'tenant'
  | 'priority'
  | 'expression'
  | 'timezone'
  | 'policy'
  | 'catchUpLimit'
  | 'bodyParam'
  | 'mappings'
  | 'rateLimit';

export type FieldErrors = Partial<Record<Field, string>>;

export const NAME_PATTERN = /^[a-z0-9][a-z0-9._-]{0,62}$/;
const PARAM_PATTERN = /^[A-Za-z_][A-Za-z0-9_]{0,63}$/;
export const MAX_MAPPINGS = 50;

export const POLICY_TEXT: Record<MissedRunPolicy, { label: string; words: string }> = {
  SKIP: { label: 'Skip', words: 'After downtime: skip the missed times and wait for the next one.' },
  RUN_ONCE: { label: 'Run once', words: 'After downtime: run once for the latest missed time.' },
  RUN_ALL: { label: 'Run all', words: 'After downtime: run every missed time, up to the catch-up limit.' },
};

export function emptyForm(timezone: string, workflow = ''): FormState {
  return {
    kind: 'CRON',
    name: '',
    description: '',
    workflow,
    version: '',
    params: '{}',
    tenant: '',
    priority: '',
    enabled: true,
    expression: '',
    timezone,
    policy: 'RUN_ONCE',
    catchUpLimit: '10',
    bodyParam: 'payload',
    mappings: [],
    rateLimit: '60',
  };
}

export function formFromTrigger(t: Trigger, timezone: string): FormState {
  return {
    kind: t.kind,
    name: t.name,
    description: t.description ?? '',
    workflow: t.workflow.name,
    version: t.workflow.version === null ? '' : String(t.workflow.version),
    params: JSON.stringify(t.params, null, 2),
    tenant: t.tenant ?? '',
    priority: t.priority === null ? '' : String(t.priority),
    enabled: t.enabled,
    expression: t.cron?.expression ?? '',
    timezone: t.cron?.timezone ?? timezone,
    policy: t.cron?.missedRunPolicy ?? 'RUN_ONCE',
    catchUpLimit: String(t.cron?.catchUpLimit ?? 10),
    bodyParam: t.webhook ? (t.webhook.bodyParam ?? '') : 'payload',
    mappings: Object.entries(t.webhook?.mappings ?? {}).map(([param, pointer]) => ({ param, pointer })),
    rateLimit: String(t.webhook?.rateLimitPerMinute ?? 60),
  };
}

/** The JSON text as an object, or the reason it is not one. */
export function parseParams(text: string): { value: Record<string, unknown> } | { error: string } {
  if (text.trim() === '') return { value: {} };
  let value: unknown;
  try {
    value = JSON.parse(text) as unknown;
  } catch (e) {
    return { error: `Not valid JSON: ${e instanceof Error ? e.message : 'parse error'}` };
  }
  if (value === null || typeof value !== 'object' || Array.isArray(value)) return { error: 'Params must be a JSON object, like { "region": "eu" }.' };
  if (text.includes('\\u0000')) return { error: 'Params must not contain the NUL character.' };
  return { value: value as Record<string, unknown> };
}

function wholeNumber(text: string, min: number, max: number): number | null {
  if (!/^\d+$/.test(text.trim())) return null;
  const n = Number(text.trim());
  return n >= min && n <= max ? n : null;
}

/** Checks the form the way the API will, so most mistakes show before a round trip. */
export function checkForm(state: FormState): { errors: FieldErrors; input: TriggerInput | null } {
  const errors: FieldErrors = {};
  if (!NAME_PATTERN.test(state.name)) {
    errors.name = state.name ? 'Use lowercase letters, digits, . _ or -, starting with a letter or digit; up to 63 characters.' : 'Give the trigger a name.';
  }
  if (state.description.length > 500) errors.description = 'Keep the description under 500 characters.';
  if (!state.workflow) errors.workflow = 'Pick the workflow to start.';
  const version = state.version === '' ? null : wholeNumber(state.version, 1, Number.MAX_SAFE_INTEGER);
  if (state.version !== '' && version === null) errors.version = 'Pick a version or the latest.';
  const params = parseParams(state.params);
  if ('error' in params) errors.params = params.error;
  const tenantError = tenantFieldError(state.tenant);
  if (tenantError) errors.tenant = tenantError;
  if (state.priority !== '' && priorityOf(state.priority) === null) errors.priority = 'Pick a priority from 0 to 9, or the workflow\'s.';

  const base = {
    name: state.name,
    kind: state.kind,
    enabled: state.enabled,
    description: state.description.trim() === '' ? null : state.description.trim(),
    workflow: { name: state.workflow, version },
    params: 'value' in params ? params.value : {},
    tenant: state.tenant.trim() === '' ? null : state.tenant.trim(),
    priority: priorityOf(state.priority),
  };

  if (state.kind === 'CRON') {
    if (!state.expression.trim()) errors.expression = 'Enter a cron expression, like 0 2 * * * for 02:00 every day.';
    if (!state.timezone) errors.timezone = 'Pick a time zone.';
    const limit = wholeNumber(state.catchUpLimit, 1, 100);
    if (state.policy === 'RUN_ALL' && limit === null) errors.catchUpLimit = 'A whole number from 1 to 100.';
    const input: TriggerInput = {
      ...base,
      cron: { expression: state.expression.trim(), timezone: state.timezone, missedRunPolicy: state.policy, catchUpLimit: limit ?? 10 },
    };
    return { errors, input: Object.keys(errors).length ? null : input };
  }

  const bodyParam = state.bodyParam.trim();
  if (bodyParam && !PARAM_PATTERN.test(bodyParam)) errors.bodyParam = 'A param name: letters, digits and _, not starting with a digit.';
  const rate = wholeNumber(state.rateLimit, 1, 600);
  if (rate === null) errors.rateLimit = 'A whole number from 1 to 600.';
  // Prototype-free: `constructor` or `__proto__` are param names like any other.
  const mappings = Object.create(null) as Record<string, string>;
  const rows = state.mappings.filter((m) => m.param.trim() || m.pointer.trim());
  if (rows.length > MAX_MAPPINGS) errors.mappings = `At most ${MAX_MAPPINGS} mappings.`;
  for (const { param, pointer } of rows) {
    const p = param.trim();
    if (!PARAM_PATTERN.test(p)) {
      errors.mappings = `"${p || '(empty)'}" is not a param name: letters, digits and _, not starting with a digit.`;
      break;
    }
    if (pointer !== '' && !pointer.startsWith('/')) {
      errors.mappings = `The pointer for "${p}" must start with / (or be empty for the whole body).`;
      break;
    }
    if (pointer.length > 500) {
      errors.mappings = `The pointer for "${p}" is longer than 500 characters.`;
      break;
    }
    if (Object.hasOwn(mappings, p)) {
      errors.mappings = `"${p}" is mapped twice.`;
      break;
    }
    mappings[p] = pointer;
  }
  const input: TriggerInput = { ...base, webhook: { bodyParam: bodyParam || null, mappings, rateLimitPerMinute: rate ?? 60 } };
  return { errors, input: Object.keys(errors).length ? null : input };
}

/** Editing these sets a new next fire time; every other edit keeps it. */
export function schedulingChanges(original: Trigger | undefined, state: FormState): ('expression' | 'time zone')[] {
  if (!original?.cron) return [];
  const out: ('expression' | 'time zone')[] = [];
  if (state.expression.trim() !== original.cron.expression) out.push('expression');
  if (state.timezone !== original.cron.timezone) out.push('time zone');
  return out;
}

// Most specific first: "cron.catchUpLimit" must not be read as "cron".
const FIELD_HINTS: [RegExp, Field][] = [
  [/webhook triggers need|webhooks? (are|is) (off|unavailable|disabled)/i, 'kind'],
  [/catch-?up ?limit/i, 'catchUpLimit'],
  [/missed-?run-?policy|missedRunPolicy/i, 'policy'],
  [/time ?zone/i, 'timezone'],
  [/rate-?limit/i, 'rateLimit'],
  [/body-?param/i, 'bodyParam'],
  [/mapping|pointer/i, 'mappings'],
  [/\btenant\b/i, 'tenant'],
  [/\bpriority\b/i, 'priority'],
  [/expression|cron|fires too often|never fires|interval/i, 'expression'],
  [/\bversion\b/i, 'version'],
  [/\bworkflow\b/i, 'workflow'],
  [/\bparams?\b/i, 'params'],
  [/description/i, 'description'],
  [/\bname\b/i, 'name'],
  [/\bkind\b/i, 'kind'],
];

export function fieldOf(text: string): Field | null {
  for (const [pattern, field] of FIELD_HINTS) if (pattern.test(text)) return field;
  return null;
}

/**
 * Puts an API refusal at the field it names. Returns the field errors and whatever could not be
 * placed (shown above the form).
 */
export function errorsFromApi(error: unknown): { fields: FieldErrors; general: string | null; webhooksOff: boolean } {
  if (!(error instanceof ApiError)) return { fields: {}, general: error instanceof Error ? error.message : 'Something went wrong.', webhooksOff: false };
  const problem = error.problem;
  const detail = problem?.detail ?? problem?.title ?? `The API answered ${error.status}.`;
  const fields: FieldErrors = {};
  for (const v of problem?.violations ?? []) {
    const field = fieldOf(v.path) ?? fieldOf(v.message);
    if (field && !fields[field]) fields[field] = v.message || detail;
  }
  const webhooksOff = error.status === 400 && /webhook triggers need/i.test(detail);
  if (Object.keys(fields).length === 0) {
    if (error.status === 409 && /name|taken|exists/i.test(detail)) fields.name = detail;
    else if (error.status === 400) {
      const field = fieldOf(detail);
      if (field) fields[field] = detail;
    }
  }
  return { fields, general: Object.keys(fields).length ? null : detail, webhooksOff };
}
