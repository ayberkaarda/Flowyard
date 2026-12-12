import { useId, useState, type ReactNode } from 'react';
import { Link } from 'react-router';
import { describeError } from '../../api/errors';
import { useRemoveWeight, useSetWeight, useTenantWeights } from '../../api/scheduling';
import { Icon } from '../../components/icons';
import { useToast } from '../../components/toastContext';
import { clock } from '../../domain/format';
import { tenantColor, slotOf, type Palette } from './palette';
import { formatCount, formatSlots, formatWait, parseWeight, TENANT_RULE, validTenant, WEIGHT_RULE, type TenantRow, type WeightChange } from './view';

function WeightEditor({ row, onDone }: { row: TenantRow; onDone: () => void }) {
  const [text, setText] = useState(String(row.weight));
  const [refused, setRefused] = useState<string | null>(null);
  const save = useSetWeight();
  const errorId = useId();
  const weight = parseWeight(text);
  const invalid = text.trim() !== '' && weight === null;
  const message = invalid ? WEIGHT_RULE : refused;

  const submit = () => {
    if (weight === null) return;
    if (weight === row.weight && row.stored) {
      onDone();
      return;
    }
    setRefused(null);
    save.mutate(
      { tenant: row.tenant, weight, description: row.description },
      {
        onSuccess: onDone,
        onError: (error) => {
          setRefused(describeError(error));
        },
      },
    );
  };

  return (
    <div className="sc-two sc-two--start" onClick={(e) => { e.stopPropagation(); }}>
      <span className="sc-wedit">
        <input
          value={text}
          inputMode="numeric"
          autoFocus
          aria-label={`Weight of ${row.tenant}`}
          aria-invalid={!!message}
          aria-describedby={errorId}
          onChange={(e) => {
            setText(e.target.value);
            setRefused(null);
          }}
          onKeyDown={(e) => {
            if (e.key === 'Enter') {
              e.preventDefault();
              submit();
            } else if (e.key === 'Escape') {
              e.preventDefault();
              onDone();
            }
          }}
        />
        <button type="button" className="btn sc-sm primary" disabled={weight === null || save.isPending} onClick={submit}>
          {save.isPending ? 'Saving…' : 'Save'}
        </button>
        <button type="button" className="btn sc-sm ghost" onClick={onDone}>
          Cancel
        </button>
      </span>
      {message ? (
        <span id={errorId} className="sc-ferr" role="alert">
          {message}
        </span>
      ) : (
        <span id={errorId} className="sc-sub">
          1 to 100 · applies at the next claim
        </span>
      )}
    </div>
  );
}

/** "Set a weight" for any tenant, also one with no work yet. */
export function NewWeightForm({ onClose, known }: { onClose: () => void; known: ReadonlySet<string> }) {
  const [tenant, setTenant] = useState('');
  // Null until edited: a tenant that already has a stored row starts from its weight and description,
  // so saving a new weight does not wipe the description (the PUT replaces it).
  const [weightText, setWeight] = useState<string | null>(null);
  const [descriptionText, setDescription] = useState<string | null>(null);
  const weights = useTenantWeights();
  const stored = weights.data?.find((w) => w.tenant === tenant.trim());
  const weight = weightText ?? (stored ? String(stored.weight) : '2');
  const description = descriptionText ?? stored?.description ?? '';
  const [touched, setTouched] = useState(false);
  const [refused, setRefused] = useState<string | null>(null);
  const save = useSetWeight();
  const toast = useToast();
  const ids = { tenant: useId(), weight: useId(), description: useId() };
  const parsed = parseWeight(weight);
  const tenantError = touched && !validTenant(tenant.trim()) ? (tenant.trim() ? TENANT_RULE : 'Name the tenant.') : null;
  const weightError = touched && parsed === null ? WEIGHT_RULE : null;
  const descriptionError = description.length > 500 ? 'Keep the description under 500 characters.' : null;

  const submit = () => {
    setTouched(true);
    const key = tenant.trim();
    if (!validTenant(key) || parsed === null || descriptionError) return;
    setRefused(null);
    save.mutate(
      { tenant: key, weight: parsed, description: description.trim() || null },
      {
        onSuccess: (row) => {
          toast.show({ tone: 'success', message: `${row.tenant} has weight ${String(row.weight)}.` });
          onClose();
        },
        onError: (error) => {
          setRefused(describeError(error));
        },
      },
    );
  };

  return (
    <form
      className="sc-newweight"
      aria-label="Set a weight"
      noValidate
      onSubmit={(e) => {
        e.preventDefault();
        submit();
      }}
    >
      <div className="field">
        <label className="field__label" htmlFor={ids.tenant}>
          Tenant
        </label>
        <input
          id={ids.tenant}
          className={`tg-input mono${tenantError ? ' tg-input--invalid' : ''}`}
          value={tenant}
          placeholder="ml-eval"
          autoComplete="off"
          spellCheck={false}
          autoFocus
          aria-invalid={!!tenantError}
          onChange={(e) => {
            setTenant(e.target.value);
          }}
        />
        <span className={tenantError ? 'sc-ferr' : 'sc-sub'} role={tenantError ? 'alert' : undefined}>
          {tenantError ??
            (known.has(tenant.trim()) ? 'Has work now: the weight applies at its next claim.' : <>Letters, digits, <span className="mono">. _ -</span>; up to 100 characters, like a workflow name.</>)}
        </span>
      </div>
      <div className="field">
        <label className="field__label" htmlFor={ids.weight}>
          Weight
        </label>
        <input
          id={ids.weight}
          className={`tg-input${weightError ? ' tg-input--invalid' : ''}`}
          value={weight}
          inputMode="numeric"
          aria-invalid={!!weightError}
          onChange={(e) => {
            setWeight(e.target.value);
          }}
        />
        {weightError && (
          <span className="sc-ferr" role="alert">
            {weightError}
          </span>
        )}
      </div>
      <div className="field">
        <label className="field__label" htmlFor={ids.description}>
          Description <span className="faint">(optional)</span>
        </label>
        <input
          id={ids.description}
          className={`tg-input${descriptionError ? ' tg-input--invalid' : ''}`}
          value={description}
          placeholder="GPU batch jobs"
          onChange={(e) => {
            setDescription(e.target.value);
          }}
        />
        {(descriptionError ?? refused) && (
          <span className="sc-ferr" role="alert">
            {descriptionError ?? refused}
          </span>
        )}
      </div>
      <div className="sc-newweight__actions">
        <button type="submit" className="btn primary" disabled={save.isPending}>
          {save.isPending ? 'Saving…' : 'Save weight'}
        </button>
        <button type="button" className="btn ghost" onClick={onClose}>
          Cancel
        </button>
      </div>
    </form>
  );
}

function RemoveWeight({ tenant }: { tenant: string }) {
  const remove = useRemoveWeight();
  const toast = useToast();
  return (
    <button
      type="button"
      className="btn sc-sm ghost"
      disabled={remove.isPending}
      onClick={(e) => {
        e.stopPropagation();
        remove.mutate(tenant, {
          onSuccess: () => {
            toast.show({ tone: 'success', message: `${tenant} is back to weight 1.` });
          },
          onError: (error) => {
            toast.show({ tone: 'error', message: describeError(error), sticky: false });
          },
        });
      }}
    >
      Remove weight
    </button>
  );
}

function ShareBar({ row, palette, scale }: { row: TenantRow; palette: Palette; scale: number }) {
  const v = row.view;
  if (!v || row.idle) {
    return (
      <span className="sc-idle">
        <i aria-hidden="true" />
        No work
      </span>
    );
  }
  const pct = (share: number) => `${String(Math.min(100, (share / scale) * 100))}%`;
  return (
    <div className="sc-share" aria-label={`${row.tenant} runs ${String(v.running)} of a fair ${formatSlots(v.fairSlots)}`}>
      <div className="sc-bar">
        <span style={{ width: pct(v.actualShare), background: tenantColor(palette, row.tenant) }} />
        <i style={{ left: pct(v.fairShare) }} />
      </div>
      <em>
        <b>{v.running}</b> of {formatSlots(v.fairSlots)}
      </em>
    </div>
  );
}

function OldestWait({ row }: { row: TenantRow }) {
  const v = row.view;
  if (!v || v.oldestWaitMillis === null) return <>—</>;
  if (row.waiting) {
    return (
      <div className="sc-two sc-two--end">
        <span className="sc-wait-time">{formatWait(v.oldestWaitMillis)}</span>
        <span className="sc-wait" data-testid="waiting">
          <Icon name="waitClock" size={12} strokeWidth={1.8} />
          Waiting
        </span>
      </div>
    );
  }
  if (row.above) {
    return (
      <div className="sc-two sc-two--end">
        <span>{formatWait(v.oldestWaitMillis)}</span>
        <span className="sc-sub">above its share</span>
      </div>
    );
  }
  return <>{formatWait(v.oldestWaitMillis)}</>;
}

export function TenantTable({
  rows,
  palette,
  selected,
  onSelect,
  scale,
  sampledAt,
  changes,
  adding,
  onAdding,
  toolbar,
}: {
  rows: TenantRow[];
  palette: Palette;
  selected: string | null;
  onSelect: (tenant: string) => void;
  scale: number;
  sampledAt: string | null;
  changes: Map<string, WeightChange>;
  adding: boolean;
  onAdding: (open: boolean) => void;
  toolbar?: ReactNode;
}) {
  const [editing, setEditing] = useState<string | null>(null);
  const withWork = rows.filter((r) => !r.idle).length;
  const idle = rows.length - withWork;
  const known = new Set(rows.map((r) => r.tenant));

  return (
    <section className="card" aria-label="Tenants" style={{ overflow: 'hidden' }}>
      <div className="card-head sc-tenants-head">
        <h2>Tenants</h2>
        <span className="sc-sub" style={{ fontSize: 13 }}>
          {withWork} with work{idle ? ` · ${String(idle)} idle with a weight` : ''}
          {sampledAt ? ` · from the sample at ${clock(sampledAt)}` : ''}
        </span>
        <span className="grow" />
        {toolbar}
        <button
          type="button"
          className="btn sc-sm"
          aria-expanded={adding}
          onClick={() => {
            onAdding(!adding);
          }}
        >
          <Icon name="plus" size={14} strokeWidth={1.8} />
          Set a weight
        </button>
      </div>
      {adding && (
        <NewWeightForm
          known={known}
          onClose={() => {
            onAdding(false);
          }}
        />
      )}
      <div className="table-wrap">
        <table className="rt sc-table">
          <thead>
            <tr>
              <th scope="col">Tenant</th>
              <th scope="col">Weight</th>
              <th scope="col" className="num">
                Running
              </th>
              <th scope="col" className="num">
                Available
              </th>
              <th scope="col" className="num">
                Delayed
              </th>
              <th scope="col" className="num">
                Oldest wait
              </th>
              <th scope="col">Running against fair share</th>
              <th scope="col">
                <span className="sr-only">Actions</span>
              </th>
            </tr>
          </thead>
          <tbody>
            {rows.map((row) => {
              const v = row.view;
              const change = changes.get(row.tenant);
              const on = row.tenant === selected;
              return (
                <tr
                  key={row.tenant}
                  data-tenant={row.tenant}
                  className={on ? 'sc-on' : row.idle ? 'sc-mute' : undefined}
                  aria-current={on ? 'true' : undefined}
                  onClick={(e) => {
                    if ((e.target as HTMLElement).closest('a,button,input')) return;
                    onSelect(row.tenant);
                  }}
                >
                  <td>
                    {/* The row is clickable for the mouse; this button is the keyboard's way to select. */}
                    <button
                      type="button"
                      className="sc-name"
                      aria-pressed={on}
                      aria-label={`Select ${row.tenant}`}
                      onClick={() => {
                        onSelect(row.tenant);
                      }}
                    >
                      <span
                        className={`tsw${row.idle && !slotOf(palette, row.tenant) ? ' tsw--idle' : ''}`}
                        style={{ background: tenantColor(palette, row.tenant) }}
                        aria-hidden="true"
                      />
                      <span className="sc-two">
                        <b style={row.idle ? { color: 'var(--fy-ink-2)' } : undefined}>{row.tenant}</b>
                        {row.description && <span className="sc-sub">{row.description}</span>}
                      </span>
                    </button>
                  </td>
                  <td>
                    {editing === row.tenant ? (
                      <WeightEditor
                        row={row}
                        onDone={() => {
                          setEditing(null);
                        }}
                      />
                    ) : (
                      <div className="sc-two sc-two--start">
                        <button
                          type="button"
                          className="sc-wt"
                          aria-label={`Weight of ${row.tenant}: ${String(row.weight)}, edit`}
                          onClick={(e) => {
                            e.stopPropagation();
                            setEditing(row.tenant);
                          }}
                        >
                          {row.weight}
                          <Icon name="pencil" size={12} strokeWidth={1.8} />
                        </button>
                        {change && change.to === row.weight && (
                          <span className="sc-sub">
                            was {change.from} until {clock(change.at).slice(0, 5)}
                          </span>
                        )}
                      </div>
                    )}
                  </td>
                  <td className="num">{v?.running ?? 0}</td>
                  <td className="num">{v ? formatCount(v.available, v.availableCapped) : 0}</td>
                  <td className="num" style={v && v.delayed > 0 ? undefined : { color: 'var(--fy-ink-3)' }}>
                    {v && v.delayed > 0 ? (
                      <div className="sc-two sc-two--end">
                        <span>{formatCount(v.delayed, v.delayedCapped)}</span>
                        <span className="sc-sub">retries in backoff</span>
                      </div>
                    ) : (
                      0
                    )}
                  </td>
                  <td className="num">
                    <OldestWait row={row} />
                  </td>
                  <td>
                    <ShareBar row={row} palette={palette} scale={scale} />
                  </td>
                  <td>
                    {row.idle && row.stored ? (
                      <RemoveWeight tenant={row.tenant} />
                    ) : (
                      <Link to={`/runs?tenant=${encodeURIComponent(row.tenant)}`} aria-label={`Runs of ${row.tenant}`} style={{ fontWeight: 600 }}>
                        Runs
                      </Link>
                    )}
                  </td>
                </tr>
              );
            })}
          </tbody>
        </table>
      </div>
      <div className="card-foot">
        <span>
          Bar: share of running tasks (0 to {Math.round(scale * 100)} %), tick at the fair share. Waiting: oldest wait over 10 s while below the fair share. A
          tenant without a weight has weight 1.
        </span>
        <span>Sorted by running</span>
      </div>
    </section>
  );
}
