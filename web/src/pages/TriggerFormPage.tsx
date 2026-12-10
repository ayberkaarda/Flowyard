import { useQueryClient } from '@tanstack/react-query';
import { useEffect, useId, useMemo, useState, type ReactNode } from 'react';
import { Link, useNavigate, useParams } from 'react-router';
import { ApiError } from '../api/client';
import { useWorkflow, useWorkflows, useWorkflowVersion } from '../api/queries';
import { triggerKeys, useCreateTrigger, useCronPreview, useTrigger, useTriggers, useUpdateTrigger, useWebhooksLearnedOff } from '../api/triggerQueries';
import type { MissedRunPolicy, Trigger } from '../api/triggers';
import { ErrorCard } from '../components/ErrorCard';
import { Icon } from '../components/icons';
import { useToast } from '../components/toastContext';
import { Skeleton } from '../components/ui';
import { cronInWords } from '../features/triggers/cronWords';
import { MAX_MAPPINGS, POLICY_TEXT, checkForm, emptyForm, errorsFromApi, formFromTrigger, schedulingChanges, type Field, type FieldErrors, type FormState } from '../features/triggers/form';
import { effectiveScheduling, priorityOf, workflowScheduling } from '../features/scheduling/resolve';
import { DefaultsHint, PrioritySelect, TenantInput } from '../features/scheduling/SchedulingFields';
import { WithinTenantNote } from '../features/scheduling/TenantBadge';
import { NavigationGuard } from '../features/triggers/NavigationGuard';
import { SecretDialog } from '../features/triggers/SecretDialog';
import { browserZone, intervalWords, needsSeconds, relative, timeZoneOptions, zoneDay, zoneHasClockChanges, zoneTime } from '../features/triggers/time';
import { webhooksAvailability } from '../features/triggers/triggerView';
import { useDebounced } from '../hooks/useDebounced';
import { useNow } from '../hooks/useNow';

const POLICIES: MissedRunPolicy[] = ['SKIP', 'RUN_ONCE', 'RUN_ALL'];
const WEBHOOKS_OFF = 'Webhooks are off on this deployment: they need operator authentication and FLOWYARD_TRIGGERS_SECRET_KEY.';

function FieldShell({ label, hint, error, htmlFor, children }: { label: ReactNode; hint?: ReactNode; error?: string; htmlFor?: string; children: ReactNode }) {
  return (
    <div className="field">
      {htmlFor ? (
        <label className="field__label" htmlFor={htmlFor}>
          {label}
        </label>
      ) : (
        <span className="field__label">{label}</span>
      )}
      {children}
      {error ? (
        <span className="field__error" role="alert" data-testid={htmlFor ? `error-${htmlFor}` : undefined}>
          {error}
        </span>
      ) : (
        hint && <span className="field__hint">{hint}</span>
      )}
    </div>
  );
}

/** The live cron preview beside the form: normalized form, minimum interval and the next 5 times, or the API's refusal. */
/** The expression and zone once they have settled for 300 ms, and the API's preview of them. */
function useSettledPreview(expression: string, timezone: string, enabled: boolean) {
  const settledExpr = useDebounced(expression.trim(), 300);
  const settledZone = useDebounced(timezone, 300);
  const preview = useCronPreview(settledExpr, settledZone, enabled);
  const typing = settledExpr !== expression.trim() || settledZone !== timezone;
  const refused = preview.isError ? (preview.error instanceof ApiError ? (preview.error.problem?.detail ?? preview.error.message) : 'The preview could not be checked.') : null;
  return { settledExpr, settledZone, preview, typing, refused: typing ? null : refused };
}

type SettledPreview = ReturnType<typeof useSettledPreview>;

function CronPreviewCard({ expression, policy, settled }: { expression: string; policy: MissedRunPolicy; settled: SettledPreview }) {
  const { settledExpr, settledZone, preview, typing, refused } = settled;
  const now = useNow(1000);
  const words = preview.data ? (cronInWords(preview.data.normalized) ?? cronInWords(settledExpr)) : null;
  const seconds = preview.data ? needsSeconds(preview.data.nextFireTimes, preview.data.normalized) : false;

  return (
    <aside className="card tg-preview" aria-label="Preview" aria-live="polite" data-testid="cron-preview">
      <span className="label">Preview, checked by the API as you type</span>
      {!expression.trim() ? (
        <p className="faint">Enter an expression to see when it fires.</p>
      ) : refused ? (
        <div className="banner banner--error" data-testid="preview-error">
          <Icon name="warning" size={16} strokeWidth={1.8} />
          <span>{refused}</span>
        </div>
      ) : preview.data ? (
        <div className={typing || preview.isFetching ? 'tg-preview__body tg-preview__body--stale' : 'tg-preview__body'}>
          <h2 className="disp tg-big">{words ?? 'Custom schedule'}</h2>
          <span className="muted">
            Runs as <span className="mono tg-ink">{preview.data.normalized}</span> · minimum interval{' '}
            <b className="tg-ink" data-testid="preview-interval">
              {intervalWords(preview.data.minIntervalSeconds)}
            </b>
          </span>
          <ol className="tg-rail tg-rail--compact">
            {preview.data.nextFireTimes.map((t) => (
              <li key={t}>
                <span className="tg-rail__stop" aria-hidden="true" />
                <span className="tg-rail__day">{zoneDay(t, settledZone)}</span>
                <span className="tg-rail__t">{zoneTime(t, settledZone, seconds)}</span>
                <span className="tg-rail__in">{relative(t, now)}</span>
              </li>
            ))}
          </ol>
          <p className="tg-note">
            Times in {settledZone}
            {settledZone === browserZone() ? ', your zone' : ''}. {POLICY_TEXT[policy].words}
          </p>
        </div>
      ) : (
        <div aria-busy="true" style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
          <Skeleton width="70%" height={28} />
          <Skeleton width="100%" height={160} />
        </div>
      )}
    </aside>
  );
}

function KindChoice({
  value,
  locked,
  webhooks,
  onChange,
  error,
}: {
  value: FormState['kind'];
  locked: boolean;
  webhooks: boolean | null;
  onChange: (kind: FormState['kind']) => void;
  error?: string;
}) {
  const name = useId();
  const options = [
    { kind: 'CRON' as const, icon: 'clock' as const, title: 'Cron schedule', text: 'Starts runs at set times in a time zone.' },
    {
      kind: 'WEBHOOK' as const,
      icon: 'hook' as const,
      title: webhooks === false ? 'Webhook, off here' : 'Webhook',
      text: webhooks === false ? WEBHOOKS_OFF : 'Another system calls a signed URL to start a run.',
    },
  ];
  return (
    <FieldShell label="Kind" error={error} hint={locked ? 'The kind of a trigger is fixed once it exists.' : undefined}>
      <div className="tg-kinds" role="radiogroup" aria-label="Kind">
        {options.map((o) => {
          const disabled = (locked && o.kind !== value) || (o.kind === 'WEBHOOK' && webhooks === false && value !== 'WEBHOOK');
          return (
            <label key={o.kind} className={`tg-ko${value === o.kind ? ' tg-ko--on' : ''}${disabled ? ' tg-ko--off' : ''}`}>
              <input
                type="radio"
                name={name}
                value={o.kind}
                checked={value === o.kind}
                disabled={disabled}
                onChange={() => {
                  onChange(o.kind);
                }}
              />
              <span className="tg-ko__icon">
                <Icon name={o.icon} size={18} strokeWidth={1.8} />
              </span>
              <span>
                <b>{o.title}</b>
                <span>{o.text}</span>
              </span>
            </label>
          );
        })}
      </div>
    </FieldShell>
  );
}

function TriggerForm({ original, initial }: { original?: Trigger; initial: FormState }) {
  const [state, setState] = useState<FormState>(initial);
  const [errors, setErrors] = useState<FieldErrors>({});
  const [general, setGeneral] = useState<string | null>(null);
  const [created, setCreated] = useState<{ id: string; name: string; secret: string } | null>(null);
  // Where to go once nothing holds the page any more (the guard below is released first).
  const [leaveTo, setLeaveTo] = useState<string | null>(null);
  const workflows = useWorkflows();
  const workflow = useWorkflow(state.workflow || null);
  const list = useTriggers();
  const learnedOff = useWebhooksLearnedOff();
  const client = useQueryClient();
  const create = useCreateTrigger();
  const update = useUpdateTrigger(original?.id ?? '');
  const navigate = useNavigate();
  const toast = useToast();
  const zones = useMemo(() => timeZoneOptions(state.timezone), [state.timezone]);
  const webhooks = webhooksAvailability(list.data, learnedOff);
  const editing = !!original;
  const pending = create.isPending || update.isPending;
  const resets = schedulingChanges(original, state);
  const settled = useSettledPreview(state.expression, state.timezone, state.kind === 'CRON');
  const ids = {
    name: useId(),
    description: useId(),
    workflow: useId(),
    version: useId(),
    params: useId(),
    tenant: useId(),
    priority: useId(),
    schedulingHint: useId(),
    expression: useId(),
    timezone: useId(),
    catchUpLimit: useId(),
    bodyParam: useId(),
    rateLimit: useId(),
    enabled: useId(),
  };

  const set = <K extends keyof FormState>(key: K, value: FormState[K]) => {
    setState((s) => ({ ...s, [key]: value }));
    if (errors[key as Field]) setErrors((e) => ({ ...e, [key]: undefined }));
  };

  const versions = workflow.data?.versions.map((v) => v.version).sort((a, b) => b - a) ?? [];
  const latest = workflow.data?.latest.version;
  // The definition the trigger would run decides what an empty tenant or priority means.
  const pinned = useWorkflowVersion(state.workflow || null, state.version === '' ? null : Number(state.version));
  const definition = state.version === '' ? workflow.data?.latest.definition : pinned.data?.definition;
  const schedulingDefaults = workflowScheduling(definition, state.workflow || 'the workflow');
  const applied = effectiveScheduling(state.tenant, state.priority, schedulingDefaults);

  const submit = () => {
    setGeneral(null);
    const checked = checkForm(state);
    setErrors(checked.errors);
    if (!checked.input) return;
    const onError = (error: unknown) => {
      const placed = errorsFromApi(error);
      setErrors(placed.fields);
      setGeneral(placed.general);
      if (placed.webhooksOff) client.setQueryData(triggerKeys.webhooksOff, true);
    };
    if (original) {
      update.mutate(checked.input, {
        onSuccess: (t) => {
          toast.show({ tone: 'success', message: `${t.name} saved.` });
          void navigate(`/triggers/${t.id}`);
        },
        onError,
      });
      return;
    }
    // The secret is handed over beside the mutation, never as its result (see useCreateTrigger).
    const box: { secret: string | null } = { secret: null };
    create.mutate(
      {
        input: checked.input,
        onSecret: (secret) => {
          box.secret = secret;
        },
      },
      {
        onSuccess: (trigger) => {
          if (trigger.kind === 'WEBHOOK' && box.secret) {
            setCreated({ id: trigger.id, name: trigger.name, secret: box.secret });
            box.secret = null;
            return;
          }
          toast.show({ tone: 'success', message: `${trigger.name} created.` });
          setLeaveTo(`/triggers/${trigger.id}`);
        },
        onError,
      },
    );
  };

  const holding = create.isPending || created !== null;
  useEffect(() => {
    if (leaveTo && !holding) void navigate(leaveTo);
  }, [leaveTo, holding, navigate]);

  const input = (key: 'name' | 'description' | 'catchUpLimit' | 'bodyParam' | 'rateLimit' | 'expression', extra: { mono?: boolean; placeholder?: string; inputMode?: 'numeric' } = {}) => (
    <input
      id={ids[key]}
      className={`tg-input${extra.mono ? ' mono' : ''}${errors[key] ? ' tg-input--invalid' : ''}`}
      value={state[key]}
      placeholder={extra.placeholder}
      inputMode={extra.inputMode}
      autoComplete="off"
      spellCheck={false}
      aria-invalid={!!errors[key]}
      onChange={(e) => {
        set(key, e.target.value);
      }}
    />
  );

  return (
    <>
      <div className="tg-form-grid">
        <form
          className="card tg-form"
          aria-label={editing ? `Edit ${original.name}` : 'New trigger'}
          noValidate
          onSubmit={(e) => {
            e.preventDefault();
            submit();
          }}
        >
          {editing && original.kind === 'CRON' && (
            <div className="banner tg-banner-info" data-testid="edit-note">
              <span>
                Changing the <b>expression</b> or <b>time zone</b> sets a new next fire time; name, params and policy edits keep it.
                {resets.length > 0 && <b> This edit changes the {resets.join(' and ')}.</b>}
              </span>
            </div>
          )}
          {general && (
            <div className="banner banner--error" role="alert" data-testid="form-error">
              {general}
            </div>
          )}
          <KindChoice
            value={state.kind}
            locked={editing}
            webhooks={webhooks}
            error={errors.kind}
            onChange={(kind) => {
              set('kind', kind);
            }}
          />
          <div className="tg-row">
            <FieldShell label="Name" htmlFor={ids.name} error={errors.name} hint={<>Lowercase letters, digits, <span className="mono">. _ -</span>; up to 63 characters.</>}>
              {input('name', { mono: true, placeholder: 'nightly-etl' })}
            </FieldShell>
            <FieldShell label={<>Description <span className="faint">(optional)</span></>} htmlFor={ids.description} error={errors.description}>
              {input('description', { placeholder: "Load yesterday's orders" })}
            </FieldShell>
          </div>
          <div className="tg-row">
            <FieldShell label="Workflow" htmlFor={ids.workflow} error={errors.workflow}>
              <select
                id={ids.workflow}
                className={`tg-input${errors.workflow ? ' tg-input--invalid' : ''}`}
                value={state.workflow}
                onChange={(e) => {
                  setState((s) => ({ ...s, workflow: e.target.value, version: '' }));
                  setErrors((er) => ({ ...er, workflow: undefined, version: undefined }));
                }}
              >
                <option value="">{workflows.isPending ? 'Loading workflows…' : 'Pick a workflow'}</option>
                {workflows.data?.map((w) => (
                  <option key={w.name} value={w.name}>
                    {w.name}
                  </option>
                ))}
              </select>
            </FieldShell>
            <FieldShell label="Version" htmlFor={ids.version} error={errors.version}>
              <select
                id={ids.version}
                className={`tg-input${errors.version ? ' tg-input--invalid' : ''}`}
                value={state.version}
                disabled={!state.workflow}
                onChange={(e) => {
                  set('version', e.target.value);
                }}
              >
                <option value="">Latest at fire time{latest ? ` (v${latest} now)` : ''}</option>
                {versions.map((v) => (
                  <option key={v} value={String(v)}>
                    v{v}
                  </option>
                ))}
                {state.version && !versions.includes(Number(state.version)) && <option value={state.version}>v{state.version}</option>}
              </select>
            </FieldShell>
          </div>
          {workflows.isSuccess && workflows.data.length === 0 && (
            <div className="banner banner--warn">
              <span>
                No workflow is registered yet. <Link to="/workflows/new">Register one</Link> first; a trigger starts runs of it.
              </span>
            </div>
          )}
          <FieldShell label={<>Params <span className="faint">(a JSON object every run gets)</span></>} htmlFor={ids.params} error={errors.params}>
            <textarea
              id={ids.params}
              className={`tg-json${errors.params ? ' tg-json--invalid' : ''}`}
              rows={4}
              spellCheck={false}
              value={state.params}
              onChange={(e) => {
                set('params', e.target.value);
              }}
            />
          </FieldShell>

          <section className="tg-sched" aria-labelledby={ids.schedulingHint}>
            <div className="tg-sched__head">
              <span className="field__label" id={ids.schedulingHint}>
                Scheduling
              </span>
              <span className="faint">optional, for every run this trigger starts</span>
            </div>
            <div className="sched-fields">
              <FieldShell label="Tenant" htmlFor={ids.tenant} error={errors.tenant}>
                <TenantInput
                  id={ids.tenant}
                  value={state.tenant}
                  placeholder={schedulingDefaults.tenant}
                  error={errors.tenant}
                  onChange={(v) => {
                    set('tenant', v);
                  }}
                />
              </FieldShell>
              <FieldShell label="Priority" htmlFor={ids.priority} error={errors.priority}>
                <PrioritySelect
                  id={ids.priority}
                  value={state.priority}
                  fallback={schedulingDefaults.priority}
                  fallbackLabel="Workflow's ({p})"
                  onChange={(v) => {
                    set('priority', v);
                  }}
                />
              </FieldShell>
            </div>
            <span className="field__hint sched-fields__hint">
              <DefaultsHint defaults={schedulingDefaults} subject="Empty fields use" />
              {state.kind === 'WEBHOOK' ? " A webhook payload can't set either, and mappings can't target them." : ''}
            </span>
            <WithinTenantNote tenant={applied.tenant} priority={priorityOf(state.priority)}>
              {state.kind === 'CRON'
                ? 'A missed-run catch-up lands in this tenant and is shared fairly with the rest.'
                : 'Other tenants share the workers by weight, whatever their priority.'}
            </WithinTenantNote>
          </section>

          <hr className="tg-rule" />

          {state.kind === 'CRON' ? (
            <>
              <div className="tg-row">
                <FieldShell
                  label="Cron expression"
                  htmlFor={ids.expression}
                  error={errors.expression ?? settled.refused ?? undefined}
                  hint={
                    <>
                      minute hour day month weekday, 6 fields with seconds first, or <span className="mono">@daily</span>,{' '}
                      <span className="mono">@hourly</span>…
                    </>
                  }
                >
                  {input('expression', { mono: true, placeholder: '0 2 * * *' })}
                </FieldShell>
                <FieldShell
                  label="Time zone"
                  htmlFor={ids.timezone}
                  error={errors.timezone}
                  hint={
                    zoneHasClockChanges(state.timezone)
                      ? `${state.timezone} changes its clocks. A time skipped in spring fires at the shifted time; a time repeated in autumn fires once.`
                      : `${state.timezone} has no clock changes.`
                  }
                >
                  <select
                    id={ids.timezone}
                    className={`tg-input${errors.timezone ? ' tg-input--invalid' : ''}`}
                    value={state.timezone}
                    onChange={(e) => {
                      set('timezone', e.target.value);
                    }}
                  >
                    {zones.map((z) => (
                      <option key={z} value={z}>
                        {z}
                        {z === browserZone() ? ' (your zone)' : ''}
                      </option>
                    ))}
                  </select>
                </FieldShell>
              </div>
              <FieldShell label="After downtime" error={errors.policy}>
                <div className="tg-policies" role="radiogroup" aria-label="Missed-run policy">
                  {POLICIES.map((p) => (
                    <label key={p} className={`tg-po${state.policy === p ? ' tg-po--on' : ''}`}>
                      <input
                        type="radio"
                        name="missed-run-policy"
                        value={p}
                        checked={state.policy === p}
                        onChange={() => {
                          set('policy', p);
                        }}
                      />
                      <b>{POLICY_TEXT[p].label}</b>
                      <span>
                        {p === 'SKIP'
                          ? 'Record the missed times and wait for the next one.'
                          : p === 'RUN_ONCE'
                            ? 'Run once for the latest missed time. The default.'
                            : 'Run every missed time, up to a catch-up limit.'}
                      </span>
                    </label>
                  ))}
                </div>
              </FieldShell>
              {state.policy === 'RUN_ALL' && (
                <FieldShell label="Catch-up limit" htmlFor={ids.catchUpLimit} error={errors.catchUpLimit} hint="1 to 100 runs after one outage; older missed times are recorded as skipped.">
                  <div style={{ maxWidth: 160 }}>{input('catchUpLimit', { inputMode: 'numeric' })}</div>
                </FieldShell>
              )}
            </>
          ) : (
            <>
              <div className="tg-row tg-row--narrow">
                <FieldShell label="Body goes to param" htmlFor={ids.bodyParam} error={errors.bodyParam} hint="Empty: the body is not passed whole.">
                  {input('bodyParam', { mono: true, placeholder: 'payload' })}
                </FieldShell>
                <FieldShell label="Rate limit" htmlFor={ids.rateLimit} error={errors.rateLimit} hint="firings per minute">
                  {input('rateLimit', { inputMode: 'numeric' })}
                </FieldShell>
              </div>
              <FieldShell
                label={<>Mappings <span className="faint">(param ← JSON Pointer into the body)</span></>}
                error={errors.mappings}
                hint="Params, then the body, then mappings: later ones win. A pointer that finds nothing gives null."
              >
                {state.mappings.length > 0 && (
                  <div className="tg-maps">
                    {state.mappings.map((m, i) => (
                      <div className="tg-maps__row" key={i}>
                        <input
                          className="tg-input mono"
                          aria-label={`Param ${i + 1}`}
                          placeholder="ref"
                          value={m.param}
                          onChange={(e) => {
                            set(
                              'mappings',
                              state.mappings.map((x, j) => (j === i ? { ...x, param: e.target.value } : x)),
                            );
                          }}
                        />
                        <input
                          className="tg-input mono"
                          aria-label={`Pointer ${i + 1}`}
                          placeholder="/ref"
                          value={m.pointer}
                          onChange={(e) => {
                            set(
                              'mappings',
                              state.mappings.map((x, j) => (j === i ? { ...x, pointer: e.target.value } : x)),
                            );
                          }}
                        />
                        <button
                          type="button"
                          className="btn ghost btn--icon"
                          aria-label={`Remove mapping ${i + 1}`}
                          onClick={() => {
                            set(
                              'mappings',
                              state.mappings.filter((_, j) => j !== i),
                            );
                          }}
                        >
                          <Icon name="close" size={14} />
                        </button>
                      </div>
                    ))}
                  </div>
                )}
                <div>
                  <button
                    type="button"
                    className="btn tg-btn-sm"
                    disabled={state.mappings.length >= MAX_MAPPINGS}
                    onClick={() => {
                      set('mappings', [...state.mappings, { param: '', pointer: '' }]);
                    }}
                  >
                    <Icon name="plus" size={14} />
                    Add mapping
                  </button>
                </div>
              </FieldShell>
            </>
          )}

          <label className="tg-check" htmlFor={ids.enabled}>
            <input
              id={ids.enabled}
              type="checkbox"
              checked={state.enabled}
              onChange={(e) => {
                set('enabled', e.target.checked);
              }}
            />
            {editing ? 'Enabled' : 'Start enabled'}
          </label>

          <div className="actions actions--end tg-form__foot">
            <Link to={original ? `/triggers/${original.id}` : '/triggers'} className="btn ghost">
              Cancel
            </Link>
            <button type="submit" className="btn primary" disabled={pending}>
              {pending ? 'Saving…' : editing ? 'Save changes' : 'Create trigger'}
            </button>
          </div>
        </form>
        {state.kind === 'CRON' ? (
          <CronPreviewCard expression={state.expression} policy={state.policy} settled={settled} />
        ) : (
          <aside className="card tg-preview" aria-label="How webhooks work">
            <span className="label">How it works</span>
            <h2 className="disp tg-big">A signed URL</h2>
            <p className="muted">
              After creating it you get a URL and a secret, shown once. The sender signs <span className="mono">timestamp + "." + body</span>{' '}
              with HMAC-SHA256 and sends the result in <span className="mono">X-Flowyard-Signature</span>. The trigger page has
              examples in shell and Node.
            </p>
            <p className="tg-note">Requests older than 5 minutes, unsigned or over 64 KiB are refused and start nothing.</p>
          </aside>
        )}
      </div>
      <NavigationGuard
        active={holding}
        onBlocked={() => {
          toast.show({ tone: 'error', key: 'secret-guard', sticky: false, message: 'Copy the secret and confirm before leaving: it is shown only once.' });
        }}
      />
      {created && (
        <SecretDialog
          title={`${created.name} is ready. Copy its secret.`}
          secret={created.secret}
          doneLabel="Open the trigger"
          onDone={() => {
            const id = created.id;
            setCreated(null);
            setLeaveTo(`/triggers/${id}`);
          }}
        />
      )}
    </>
  );
}

export function TriggerFormPage() {
  const { triggerId } = useParams();
  const editing = !!triggerId;
  const query = useTrigger(triggerId ?? '');
  const zone = useMemo(() => browserZone(), []);

  let body: ReactNode;
  if (!editing) {
    body = <TriggerForm initial={emptyForm(zone)} />;
  } else if (query.isPending) {
    body = <Skeleton width="100%" height={480} radius={16} />;
  } else if (query.isError) {
    body = <ErrorCard title="The trigger didn't load." error={query.error} onRetry={() => void query.refetch()} />;
  } else {
    body = <TriggerForm key={query.data.id} original={query.data} initial={formFromTrigger(query.data, zone)} />;
  }

  return (
    <>
      <div className="phead">
        <div className="phead__title" style={{ gap: 12 }}>
          <nav aria-label="Breadcrumb" className="crumbs">
            <Link to="/triggers">Triggers</Link>
            <span aria-hidden="true">/</span>
            {editing && query.data ? (
              <>
                <Link to={`/triggers/${query.data.id}`}>{query.data.name}</Link>
                <span aria-hidden="true">/</span>
                <span aria-current="page">Edit</span>
              </>
            ) : (
              <span aria-current="page">New</span>
            )}
          </nav>
          <h1 className="disp h-l">{editing ? `Edit ${query.data?.name ?? 'trigger'}` : 'New trigger'}</h1>
        </div>
      </div>
      {body}
    </>
  );
}
