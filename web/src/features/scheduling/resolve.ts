import { obj } from '../../api/normalize';
import { DEFAULT_PRIORITY, MAX_PRIORITY, MIN_PRIORITY, TENANT_RULE, validTenant } from './view';

/** What a run gets when nothing else names a tenant or priority (ADR 0010, "Resolution"). */
export interface WorkflowScheduling {
  tenant: string;
  priority: number;
  /** The definition names its own tenant (else the workflow's name applies). */
  tenantFromDefinition: boolean;
  priorityFromDefinition: boolean;
}

/** The definition's `scheduling` block, or the defaults: the workflow name and priority 5. */
export function workflowScheduling(definition: unknown, workflowName: string): WorkflowScheduling {
  const block = obj(obj(definition).scheduling);
  const tenant = typeof block.tenant === 'string' && validTenant(block.tenant) ? block.tenant : null;
  const p = block.priority;
  const priority = typeof p === 'number' && Number.isInteger(p) && p >= MIN_PRIORITY && p <= MAX_PRIORITY ? p : null;
  return {
    tenant: tenant ?? workflowName,
    priority: priority ?? DEFAULT_PRIORITY,
    tenantFromDefinition: tenant !== null,
    priorityFromDefinition: priority !== null,
  };
}

/** The tenant field: '' leaves it to the definition; anything else must be a valid key. */
export function tenantFieldError(text: string): string | null {
  const t = text.trim();
  return t === '' || validTenant(t) ? null : TENANT_RULE;
}

/** The priority select: '' leaves it to the definition. */
export function priorityOf(text: string): number | null {
  if (!/^\d$/.test(text)) return null;
  return Number(text);
}

export const PRIORITY_CHOICES: { value: number; label: string }[] = Array.from({ length: MAX_PRIORITY - MIN_PRIORITY + 1 }, (_, i) => {
  const value = MAX_PRIORITY - i;
  return { value, label: value === MAX_PRIORITY ? `${String(value)}, highest` : value === MIN_PRIORITY ? `${String(value)}, lowest` : String(value) };
});

/** What applies once the fields are read: the typed values, or the definition's. */
export function effectiveScheduling(tenant: string, priority: string, defaults: WorkflowScheduling): { tenant: string; priority: number; overridden: boolean } {
  const typed = tenant.trim();
  const usable = typed !== '' && tenantFieldError(typed) === null;
  const p = priorityOf(priority);
  return { tenant: usable ? typed : defaults.tenant, priority: p ?? defaults.priority, overridden: usable || p !== null };
}
