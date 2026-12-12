import type { ReactNode } from 'react';
import { useSchedulingOverview, useTenantWeights } from '../../api/scheduling';
import type { Palette } from './palette';
import { PRIORITY_CHOICES, type WorkflowScheduling } from './resolve';
import { PriorityBadge, TenantTag } from './TenantBadge';

/** The tenant input: empty leaves the tenant to the definition, shown as the placeholder. */
export function TenantInput({ id, value, placeholder, error, describedBy, onChange }: { id: string; value: string; placeholder: string; error?: string | null; describedBy?: string; onChange: (v: string) => void }) {
  return (
    <input
      id={id}
      className={`tg-input mono${error ? ' tg-input--invalid' : ''}`}
      value={value}
      placeholder={placeholder}
      autoComplete="off"
      spellCheck={false}
      aria-invalid={!!error}
      aria-describedby={describedBy}
      onChange={(e) => {
        onChange(e.target.value);
      }}
    />
  );
}

/** The priority select: the first option is the value that applies when none is chosen. */
export function PrioritySelect({ id, value, fallback, fallbackLabel, onChange }: { id: string; value: string; fallback: number; fallbackLabel: string; onChange: (v: string) => void }) {
  return (
    <select
      id={id}
      className="tg-input"
      value={value}
      onChange={(e) => {
        onChange(e.target.value);
      }}
    >
      <option value="">{fallbackLabel.replace('{p}', String(fallback))}</option>
      {PRIORITY_CHOICES.map((c) => (
        <option key={c.value} value={String(c.value)}>
          {c.label}
        </option>
      ))}
    </select>
  );
}

/** "Empty: billing and priority 5, from the workflow definition." */
export function DefaultsHint({ id, defaults, subject }: { id?: string; defaults: WorkflowScheduling; subject: string }) {
  const { tenant, priority, tenantFromDefinition, priorityFromDefinition } = defaults;
  let source: ReactNode;
  if (tenantFromDefinition && priorityFromDefinition) source = ', from the workflow definition';
  else if (!tenantFromDefinition && !priorityFromDefinition) source = ": the workflow's name and the default priority";
  else if (tenantFromDefinition) source = ', from the workflow definition (the priority is the default)';
  else source = ", the workflow's name and the definition's priority";
  return (
    <span id={id} className="field__hint sched-fields__hint" data-testid="scheduling-defaults">
      {subject} tenant <b>{tenant}</b> and priority <b>{priority}</b>
      {source}.
    </span>
  );
}

/** "This run: etl-urgent, new tenant, weight 1 · Priority 9", once the user overrides either value. */
export function ResolvedLine({ label, tenant, priority, palette }: { label: string; tenant: string; priority: number; palette: Palette }) {
  const overview = useSchedulingOverview();
  const weights = useTenantWeights();
  const known = overview.data?.tenants.find((t) => t.tenant === tenant)?.weight ?? weights.data?.find((w) => w.tenant === tenant)?.weight;
  const loaded = overview.isSuccess || weights.isSuccess;
  return (
    <div className="resolved" data-testid="scheduling-resolved">
      <span>{label}</span>
      <TenantTag tenant={tenant} palette={palette} idle={known === undefined} />
      {loaded && <span>{known === undefined ? 'new tenant, weight 1' : `weight ${String(known)}`}</span>}
      <span aria-hidden="true">·</span>
      <PriorityBadge priority={priority} />
    </div>
  );
}
