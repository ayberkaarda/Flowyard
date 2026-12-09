import { useMemo, useState } from 'react';
import { Link, useNavigate } from 'react-router';
import { describeError } from '../api/errors';
import { useSetTriggerEnabled, useTriggers, useWebhooksLearnedOff } from '../api/triggerQueries';
import type { Trigger, TriggerKind } from '../api/triggers';
import { ErrorCard } from '../components/ErrorCard';
import { Icon } from '../components/icons';
import { useToast } from '../components/toastContext';
import { Skeleton, Stat } from '../components/ui';
import { plural } from '../domain/format';
import { arrivedRecently } from '../features/triggers/arrivals';
import { workflowTarget } from '../features/triggers/labels';
import { EnabledSwitch, LastFiring, NextFire, WhenCell } from '../features/triggers/TriggerBits';
import { browserZone, untilClock } from '../features/triggers/time';
import { nextScheduled, webhooksAvailability } from '../features/triggers/triggerView';
import { useNow } from '../hooks/useNow';

type KindFilter = 'ALL' | TriggerKind;

const FILTERS: { id: KindFilter; label: string }[] = [
  { id: 'ALL', label: 'All' },
  { id: 'CRON', label: 'Cron' },
  { id: 'WEBHOOK', label: 'Webhook' },
];

function TriggerRow({ trigger, now, zone, fresh }: { trigger: Trigger; now: number; zone: string; fresh: boolean }) {
  const navigate = useNavigate();
  const toggle = useSetTriggerEnabled();
  const toast = useToast();
  const href = `/triggers/${trigger.id}`;
  return (
    <tr
      data-trigger-id={trigger.id}
      data-testid="trigger-row"
      className={fresh ? 'tg-fresh' : undefined}
      onClick={(e) => {
        if ((e.target as HTMLElement).closest('a, button')) return;
        void navigate(href);
      }}
    >
      <td>
        <div className="tg-two">
          <Link to={href} className="tg-name">
            {trigger.name}
          </Link>
          {trigger.description && <span className="sub tg-desc">{trigger.description}</span>}
        </div>
      </td>
      <td>
        <div className="tg-two">
          <b className="tg-wf">{trigger.workflow.name}</b>
          <span className="sub">{workflowTarget(trigger)}</span>
        </div>
      </td>
      <td>
        <WhenCell trigger={trigger} />
      </td>
      <td>
        <EnabledSwitch
          trigger={trigger}
          pending={toggle.isPending}
          onChange={(enabled) => {
            toggle.mutate(
              { id: trigger.id, enabled },
              {
                onError: (error) => {
                  toast.show({ tone: 'error', message: describeError(error), sticky: false });
                },
              },
            );
          }}
        />
      </td>
      <td>
        <NextFire trigger={trigger} now={now} zone={zone} />
      </td>
      <td>
        <LastFiring firing={trigger.lastFiring} zone={zone} />
      </td>
    </tr>
  );
}

function LoadingRows() {
  return (
    <div aria-busy="true" aria-label="Loading triggers" style={{ padding: '0 16px' }}>
      {Array.from({ length: 4 }, (_, i) => (
        <div key={i} style={{ display: 'flex', alignItems: 'center', gap: 16, padding: '24px 0', borderTop: i ? '1px solid var(--fy-line)' : 0 }}>
          <Skeleton width={150} height={14} />
          <Skeleton width={90} height={14} />
          <Skeleton width={220} height={14} />
          <Skeleton width={40} height={24} radius={999} />
          <span className="grow" />
          <Skeleton width={120} height={14} />
        </div>
      ))}
    </div>
  );
}

function EmptyTriggers({ webhooks }: { webhooks: boolean | null }) {
  return (
    <section className="card empty" aria-label="No triggers">
      <h2 className="disp empty__title">No triggers yet.</h2>
      {webhooks === false ? (
        <>
          <p>
            Cron schedules work here. Webhooks are off on this deployment: they need operator authentication (no anonymous
            mode) and a secret key in <span className="mono">FLOWYARD_TRIGGERS_SECRET_KEY</span>.
          </p>
          <div className="banner banner--warn" style={{ alignSelf: 'flex-start' }}>
            <Icon name="warning" size={16} strokeWidth={1.8} />
            <span>
              Set the key with <span className="mono">openssl rand -base64 32</span> and restart the API.
            </span>
          </div>
        </>
      ) : (
        <p style={{ maxWidth: 720 }}>
          A trigger starts runs for you. A <b>cron schedule</b> fires at set times in a time zone you pick, with a rule for
          times missed while the engine was down. A <b>webhook</b> gives another system a signed URL to call.
        </p>
      )}
      <div>
        <Link to="/triggers/new" className="btn primary">
          {webhooks === false ? 'New schedule' : 'New trigger'}
        </Link>
      </div>
    </section>
  );
}

export function TriggersPage() {
  const triggers = useTriggers();
  const learnedOff = useWebhooksLearnedOff();
  const [kind, setKind] = useState<KindFilter>('ALL');
  const [workflow, setWorkflow] = useState('');
  const now = useNow(1000);
  const zone = useMemo(() => browserZone(), []);
  const items = useMemo(() => triggers.data?.items ?? [], [triggers.data]);
  const webhooks = webhooksAvailability(triggers.data, learnedOff);

  const counts = useMemo(() => {
    const byWorkflow = workflow ? items.filter((t) => t.workflow.name === workflow) : items;
    return {
      ALL: byWorkflow.length,
      CRON: byWorkflow.filter((t) => t.kind === 'CRON').length,
      WEBHOOK: byWorkflow.filter((t) => t.kind === 'WEBHOOK').length,
    };
  }, [items, workflow]);
  const workflows = useMemo(() => [...new Set(items.map((t) => t.workflow.name))].sort(), [items]);
  const visible = items.filter((t) => (kind === 'ALL' || t.kind === kind) && (!workflow || t.workflow.name === workflow));
  const enabled = items.filter((t) => t.enabled).length;
  const next = nextScheduled(triggers.data);

  return (
    <>
      <div className="phead">
        <div className="phead__title">
          <h1 className="disp h-l">Triggers</h1>
          <p>
            {triggers.isSuccess ? `${plural(items.length, 'trigger')} · ` : ''}schedules fire on the leader, webhooks on any
            replica · updates live
          </p>
        </div>
        <div className="stats">
          <Stat value={enabled} label="enabled" accent testId="stat-enabled" />
          <Stat value={items.length - enabled} label="paused" testId="stat-paused" />
          {next !== null && <Stat value={untilClock(next - now)} label="until the next schedule" testId="stat-next" />}
          <Link to="/triggers/new" className="btn primary" style={{ marginBottom: 4 }}>
            <Icon name="plus" />
            New trigger
          </Link>
        </div>
      </div>

      {webhooks === false && items.length > 0 && (
        <div className="banner banner--warn" role="status">
          <Icon name="warning" size={16} strokeWidth={1.8} />
          <span>
            Webhooks are off on this deployment (anonymous mode or no <span className="mono">FLOWYARD_TRIGGERS_SECRET_KEY</span>):
            webhook triggers are kept but answer 404 until both are in place.
          </span>
        </div>
      )}

      {triggers.isError ? (
        <ErrorCard title="Triggers didn't load." error={triggers.error} onRetry={() => void triggers.refetch()} />
      ) : triggers.isSuccess && items.length === 0 ? (
        <EmptyTriggers webhooks={webhooks} />
      ) : (
        <section className="card" aria-label="Triggers" style={{ overflow: 'hidden' }}>
          <div className="card-head">
            <div className="seg" role="group" aria-label="Filter by kind">
              {FILTERS.map((f) => (
                <button
                  key={f.id}
                  type="button"
                  aria-pressed={kind === f.id}
                  onClick={() => {
                    setKind(f.id);
                  }}
                >
                  {f.label}
                  <b>{counts[f.id]}</b>
                </button>
              ))}
            </div>
            <span className="grow" />
            <label className="select">
              Workflow
              <select
                value={workflow}
                onChange={(e) => {
                  setWorkflow(e.target.value);
                }}
              >
                <option value="">All workflows</option>
                {workflows.map((w) => (
                  <option key={w} value={w}>
                    {w}
                  </option>
                ))}
              </select>
            </label>
          </div>
          {triggers.isPending ? (
            <LoadingRows />
          ) : (
            <div className="table-wrap">
              <table className="rt tg-table">
                <thead>
                  <tr>
                    <th scope="col">Trigger</th>
                    <th scope="col">Starts</th>
                    <th scope="col">When</th>
                    <th scope="col">Enabled</th>
                    <th scope="col">Next fire</th>
                    <th scope="col">Last firing</th>
                  </tr>
                </thead>
                <tbody>
                  {visible.map((t) => (
                    <TriggerRow key={t.id} trigger={t} now={now} zone={zone} fresh={arrivedRecently(t.lastFiring?.id, now)} />
                  ))}
                  {visible.length === 0 && (
                    <tr>
                      <td colSpan={6} className="faint" style={{ cursor: 'default' }}>
                        No {kind === 'ALL' ? '' : kind === 'CRON' ? 'cron ' : 'webhook '}triggers{workflow ? ` for ${workflow}` : ''}.
                      </td>
                    </tr>
                  )}
                </tbody>
              </table>
            </div>
          )}
        </section>
      )}
    </>
  );
}
