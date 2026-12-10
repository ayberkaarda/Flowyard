import { useId, useState } from 'react';
import { Link, useNavigate } from 'react-router';
import { describeError } from '../api/errors';
import { useStartRun, useWorkflow, useWorkflows } from '../api/queries';
import { effectiveScheduling, priorityOf, tenantFieldError, workflowScheduling } from '../features/scheduling/resolve';
import { DefaultsHint, PrioritySelect, ResolvedLine, TenantInput } from '../features/scheduling/SchedulingFields';
import { WithinTenantNote } from '../features/scheduling/TenantBadge';
import { useTenantPalette } from '../features/scheduling/useTenantPalette';
import { useToast } from './toastContext';

/** Inline confirmation for starting a run: pick a workflow, optionally its tenant and priority, start it, land on the new run. */
export function StartRunPanel({ onClose }: { onClose: () => void }) {
  const workflows = useWorkflows();
  const start = useStartRun();
  const navigate = useNavigate();
  const toast = useToast();
  const palette = useTenantPalette();
  const [chosen, setChosen] = useState<string>('');
  const [tenant, setTenant] = useState('');
  const [priority, setPriority] = useState('');
  const [touched, setTouched] = useState(false);
  const ids = { workflow: useId(), tenant: useId(), priority: useId(), hint: useId() };
  const names = workflows.data?.map((w) => w.name) ?? [];
  const selected = chosen || names[0] || '';
  const workflow = useWorkflow(selected || null);
  const defaults = workflowScheduling(workflow.data?.latest.definition, selected);
  const tenantError = touched || tenant.trim().length > 0 ? tenantFieldError(tenant) : null;
  const applied = effectiveScheduling(tenant, priority, defaults);

  if (workflows.isSuccess && names.length === 0) {
    return (
      <section className="confirm" aria-labelledby="start-title">
        <h3 id="start-title" className="disp">Nothing to start yet.</h3>
        <p>Runs start from a registered workflow. Register one first; it takes a JSON definition.</p>
        <div className="actions actions--end">
          <button type="button" className="btn ghost" onClick={onClose}>
            Close
          </button>
          <Link to="/workflows/new" className="btn primary">
            Register workflow
          </Link>
        </div>
      </section>
    );
  }

  const submit = () => {
    setTouched(true);
    if (tenantFieldError(tenant)) return;
    start.mutate(
      { workflow: selected, tenant: tenant.trim() || null, priority: priorityOf(priority) },
      {
        onSuccess: (run) => {
          void navigate(`/runs/${run.id}`);
        },
        onError: (error) => {
          toast.show({ tone: 'error', message: describeError(error), sticky: false });
        },
      },
    );
  };

  return (
    <section className="confirm" aria-labelledby="start-title">
      <h3 id="start-title" className="disp">Start a run</h3>
      <p>The run uses the latest version of the workflow and shows up live in the list.</p>
      <div className="start-grid">
        <div className="field">
          <label className="field__label" htmlFor={ids.workflow}>
            Workflow
          </label>
          <select
            id={ids.workflow}
            className="tg-input"
            value={selected}
            onChange={(e) => {
              setChosen(e.target.value);
            }}
            disabled={!names.length}
          >
            {names.map((name) => (
              <option key={name} value={name}>
                {name}
              </option>
            ))}
          </select>
        </div>
        <div className="field">
          <label className="field__label" htmlFor={ids.tenant}>
            Tenant <span className="faint">(optional)</span>
          </label>
          <TenantInput id={ids.tenant} value={tenant} placeholder={defaults.tenant} error={tenantError} describedBy={ids.hint} onChange={setTenant} />
        </div>
        <div className="field">
          <label className="field__label" htmlFor={ids.priority}>
            Priority
          </label>
          <PrioritySelect
            id={ids.priority}
            value={priority}
            fallback={defaults.priority}
            fallbackLabel={defaults.priorityFromDefinition ? "{p}, workflow's" : '{p}, default'}
            onChange={setPriority}
          />
        </div>
      </div>
      {tenantError ? (
        <span id={ids.hint} className="field__error" role="alert">
          {tenantError}
        </span>
      ) : (
        <DefaultsHint id={ids.hint} defaults={defaults} subject="Empty:" />
      )}
      {applied.overridden && <ResolvedLine label="This run:" tenant={applied.tenant} priority={applied.priority} palette={palette} />}
      <WithinTenantNote tenant={applied.tenant} priority={priorityOf(priority)}>
        {priorityOf(priority) !== null && applied.tenant === defaults.tenant
          ? `To get ahead of another tenant's backlog, start the run in a tenant of its own: it gets a fair share at once.`
          : undefined}
      </WithinTenantNote>
      <div className="actions actions--end">
        <button type="button" className="btn ghost" onClick={onClose}>
          Not now
        </button>
        <button type="button" className="btn primary" disabled={!selected || start.isPending} onClick={submit}>
          {start.isPending ? 'Starting…' : 'Start run'}
        </button>
      </div>
    </section>
  );
}
