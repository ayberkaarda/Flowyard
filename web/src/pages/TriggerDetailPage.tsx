import { useMemo, useState } from 'react';
import { Link, useParams } from 'react-router';
import { ApiError } from '../api/client';
import { describeError } from '../api/errors';
import { useCronPreview, useSetTriggerEnabled, useTrigger, useTriggerDeleted, useTriggerFirings, useFiringRunStates } from '../api/triggerQueries';
import type { Trigger } from '../api/triggers';
import { ErrorCard } from '../components/ErrorCard';
import { compactJson } from '../components/json';
import { Icon } from '../components/icons';
import { useToast } from '../components/toastContext';
import { Skeleton, StateChip } from '../components/ui';
import { plural, shortId } from '../domain/format';
import { runStateMeta } from '../domain/taskState';
import { arrivedRecently } from '../features/triggers/arrivals';
import { cronInWords } from '../features/triggers/cronWords';
import { POLICY_TEXT } from '../features/triggers/form';
import { SigningExample } from '../features/triggers/SigningExample';
import { browserZone, intervalWords, localNote, needsSeconds, relative, zoneCity, zoneDay, zoneDayTime, zoneHasClockChanges, zoneTime } from '../features/triggers/time';
import { DeleteTriggerButton, FireNowPanel, RotateSecretButton } from '../features/triggers/TriggerActions';
import { SOURCE_LABEL, missedText, workflowTarget } from '../features/triggers/labels';
import { KindTag, OutcomeChip } from '../features/triggers/TriggerBits';
import { flattenFirings } from '../features/triggers/triggerView';
import { useNow } from '../hooks/useNow';

/** Smallest gap between neighbouring slots of the listed times, in seconds (the API's own figure is in the preview only). */
function gapOf(times: string[]): number | null {
  let best: number | null = null;
  for (let i = 1; i < times.length; i++) {
    const a = Date.parse(times[i - 1] ?? '');
    const b = Date.parse(times[i] ?? '');
    if (Number.isNaN(a) || Number.isNaN(b)) continue;
    const gap = Math.round((b - a) / 1000);
    if (best === null || gap < best) best = gap;
  }
  return best;
}

function ScheduleCard({ trigger, now, zone }: { trigger: Trigger; now: number; zone: string }) {
  const cron = trigger.cron;
  // The exact minimum interval comes from the API's analysis of the expression; the listed times are a fallback.
  const preview = useCronPreview(cron?.expression ?? '', cron?.timezone ?? '', !!cron);
  const gap = preview.data?.minIntervalSeconds ?? gapOf(trigger.upcoming);
  if (!cron) return null;
  const words = cronInWords(cron.normalized) ?? cronInWords(cron.expression);
  const tz = cron.timezone;
  const seconds = needsSeconds(trigger.upcoming, cron.normalized);
  return (
    <section className="card tg-panel" aria-label="Schedule">
      <div className="tg-panel__title">
        <span className="label">Schedule</span>
        <h2 className="disp tg-big">{words ?? 'Custom schedule'}</h2>
        <span className="muted">
          <span className="mono tg-ink">{cron.expression}</span>
          {cron.normalized !== cron.expression && (
            <>
              {' '}
              runs as <span className="mono tg-ink">{cron.normalized}</span>
            </>
          )}{' '}
          in {tz}
        </span>
      </div>
      <div className="tg-panel__title">
        <span className="label">Next {trigger.upcoming.length || ''} fire times</span>
        {trigger.upcoming.length > 0 ? (
          <ol className="tg-rail" data-testid="upcoming">
            {trigger.upcoming.map((t) => (
              <li key={t}>
                <span className="tg-rail__stop" aria-hidden="true" />
                <span className="tg-rail__day">{zoneDay(t, tz)}</span>
                <span className="tg-rail__t">{zoneTime(t, tz, seconds)}</span>
                <span className="tg-rail__here">{localNote(t, tz, zone, seconds)}</span>
                <span className="tg-rail__in">{relative(t, now)}</span>
              </li>
            ))}
          </ol>
        ) : (
          <p className="faint">
            {!trigger.enabled
              ? 'Paused: nothing is scheduled until it is resumed.'
              : cron.nextFireAt === null
                ? 'This expression never fires again.'
                : 'Reading the next fire times…'}
          </p>
        )}
      </div>
      <div className="tg-figs">
        <div className="tg-fig">
          <span className="tg-fig__v disp">{gap !== null ? intervalWords(gap) : '—'}</span>
          <span className="label">minimum interval between two fire times</span>
        </div>
        <div className="tg-fig">
          <span className="tg-fig__v disp">{POLICY_TEXT[cron.missedRunPolicy].label}</span>
          <span className="label">missed-run policy{cron.missedRunPolicy === 'RUN_ALL' ? `, up to ${cron.catchUpLimit}` : ''}</span>
        </div>
      </div>
      <div className="tg-policy">
        <Icon name="retry" size={18} strokeWidth={1.8} />
        <span>
          <b>{POLICY_TEXT[cron.missedRunPolicy].words}</b>{' '}
          <span className="muted">
            Times missed while the engine was down are recorded in the history; a time less than a minute late still fires as
            scheduled. Paused time is not caught up.
          </span>
        </span>
      </div>
    </section>
  );
}

function WebhookCard({ trigger, zone }: { trigger: Trigger; zone: string }) {
  const hook = trigger.webhook;
  const [copied, setCopied] = useState(false);
  if (!hook) return null;
  const url = `${window.location.origin}/api${hook.path}`;
  return (
    <section className="card tg-panel" aria-label="Webhook">
      <span className="label">Endpoint</span>
      <div className="tg-url">
        <code data-testid="webhook-url">{url}</code>
        <button
          type="button"
          className="btn tg-btn-sm"
          onClick={() => {
            void navigator.clipboard
              .writeText(url)
              .then(() => {
                setCopied(true);
              })
              .catch(() => {
                setCopied(false);
              });
          }}
        >
          <Icon name="copy" size={14} />
          {copied ? 'Copied' : 'Copy'}
        </button>
      </div>
      {!hook.available && (
        <div className="banner banner--warn">
          <Icon name="warning" size={16} strokeWidth={1.8} />
          <span>
            Webhooks are off on this deployment: they need operator authentication and{' '}
            <span className="mono">FLOWYARD_TRIGGERS_SECRET_KEY</span>. This URL answers 404 until then.
          </span>
        </div>
      )}
      {hook.available && !hook.secretReadable && (
        <div className="banner banner--warn">
          <Icon name="warning" size={16} strokeWidth={1.8} />
          <span>The stored secret can't be read with this API's key, so every request is refused. Rotate it to get a new one.</span>
        </div>
      )}
      <dl className="kv tg-kv">
        <dt>Secret</dt>
        <dd>
          <span className="mono">fys_…{hook.secretHint ?? '????'}</span>{' '}
          <span className="faint">
            · revision {hook.secretRevision}
            {hook.secretRotatedAt ? `, rotated ${zoneDayTime(hook.secretRotatedAt, zone)}` : ''}
          </span>
        </dd>
        {hook.previousSecretValidUntil && (
          <>
            <dt>Previous secret</dt>
            <dd>accepted until {zoneDayTime(hook.previousSecretValidUntil, zone)}</dd>
          </>
        )}
        <dt>Body goes to</dt>
        <dd>{hook.bodyParam ? <span className="mono">{hook.bodyParam}</span> : <span className="faint">not passed whole</span>}</dd>
        <dt>Mappings</dt>
        <dd>
          {Object.keys(hook.mappings).length === 0 ? (
            <span className="faint">none</span>
          ) : (
            Object.entries(hook.mappings).map(([param, pointer]) => (
              <div key={param}>
                <span className="mono">{param}</span> ← <span className="mono">{pointer || '(whole body)'}</span>
              </div>
            ))
          )}
        </dd>
        <dt>Rate limit</dt>
        <dd>{hook.rateLimitPerMinute} firings per minute, all replicas together</dd>
      </dl>
      <div className="tg-panel__foot">
        <RotateSecretButton trigger={trigger} />
        <span className="faint">The old secret keeps working for 24 h, so senders can switch.</span>
      </div>
    </section>
  );
}

function SettingsCard({ trigger, zone }: { trigger: Trigger; zone: string }) {
  const params = Object.keys(trigger.params).length ? compactJson(trigger.params) : null;
  const tz = trigger.cron?.timezone;
  return (
    <section className="card tg-panel" aria-label="Settings">
      <span className="label">Settings</span>
      <dl className="kv tg-kv">
        <dt>Workflow</dt>
        <dd>
          <Link to={`/workflows/${encodeURIComponent(trigger.workflow.name)}`}>{trigger.workflow.name}</Link> ·{' '}
          {trigger.workflow.version === null ? 'latest version at fire time' : `pinned to v${trigger.workflow.version}`}
        </dd>
        {tz && (
          <>
            <dt>Time zone</dt>
            <dd>
              {tz} <span className="faint">· {zoneHasClockChanges(tz) ? 'changes its clocks' : 'no clock changes'}</span>
            </dd>
          </>
        )}
        {trigger.description && (
          <>
            <dt>Description</dt>
            <dd>{trigger.description}</dd>
          </>
        )}
        <dt>Created</dt>
        <dd>{zoneDayTime(trigger.createdAt, zone)}</dd>
        <dt>Changed</dt>
        <dd>{zoneDayTime(trigger.updatedAt, zone)}</dd>
      </dl>
      <div className="field">
        <span className="label">Params every run gets</span>
        <pre className="tg-code tg-code--short">{params ?? '{}'}</pre>
      </div>
    </section>
  );
}

function HistoryCard({ trigger, zone, now }: { trigger: Trigger; zone: string; now: number }) {
  const history = useTriggerFirings(trigger.id);
  const firings = useMemo(() => flattenFirings(history.data), [history.data]);
  const runIds = useMemo(() => firings.flatMap((f) => (f.runId ? [f.runId] : [])), [firings]);
  const states = useFiringRunStates(trigger.id, runIds);
  const tz = trigger.cron?.timezone ?? zone;

  return (
    <section className="card" aria-label="Firing history" style={{ overflow: 'hidden' }}>
      <div className="card-head">
        <h2 className="panel-title">Firing history</h2>
        <span className="faint" style={{ fontSize: 13 }}>
          newest first · updates live
        </span>
        <span className="grow" />
        <span className="faint" style={{ fontSize: 13 }}>
          History is kept 30 days, at most 1,000 rows
        </span>
      </div>
      {history.isError && firings.length === 0 ? (
        <div className="banner banner--error" role="alert" style={{ margin: 16 }}>
          The history didn't load: {describeError(history.error)}
        </div>
      ) : history.isPending ? (
        <div aria-busy="true" style={{ padding: 16, display: 'flex', flexDirection: 'column', gap: 16 }}>
          {[0, 1, 2].map((i) => (
            <Skeleton key={i} width="100%" height={18} />
          ))}
        </div>
      ) : firings.length === 0 ? (
        <p className="faint" style={{ padding: 16 }}>
          {trigger.kind === 'CRON' ? 'Nothing has fired yet. The first scheduled time shows up here as it happens.' : 'No request has started a run yet. Accepted requests show up here as they arrive.'}
        </p>
      ) : (
        <div className="table-wrap">
          <table className="rt tg-table tg-table--tight">
            <thead>
              <tr>
                <th scope="col">Fired at</th>
                <th scope="col">Source</th>
                <th scope="col">Scheduled for</th>
                <th scope="col">Outcome</th>
                <th scope="col">Missed</th>
                <th scope="col">Run</th>
              </tr>
            </thead>
            <tbody>
              {firings.map((f) => {
                const state = f.runId ? states.get(f.runId) : undefined;
                const meta = state ? runStateMeta(state) : null;
                const missed = missedText(f);
                return (
                  <tr key={f.id} data-testid="firing-row" data-firing-id={f.id} data-source={f.source} className={arrivedRecently(f.id, now) ? 'tg-fresh' : undefined}>
                    <td className="tg-num">{zoneDayTime(f.firedAt, zone, true)}</td>
                    <td>
                      <span title={f.leaderEpoch !== null ? `Leader epoch ${f.leaderEpoch}` : undefined}>{SOURCE_LABEL[f.source]}</span>
                    </td>
                    <td className={f.scheduledFor ? undefined : 'faint'}>
                      {f.scheduledFor ? (
                        <span title={`${zoneDayTime(f.scheduledFor, zone)} your time`}>
                          {zoneDayTime(f.scheduledFor, tz)}
                          {tz !== zone && <span className="faint"> {zoneCity(tz)}</span>}
                        </span>
                      ) : (
                        '—'
                      )}
                    </td>
                    <td>
                      <div className="tg-two">
                        <OutcomeChip outcome={f.outcome} small />
                        {f.reason && <span className="sub tg-reason">{f.reason}</span>}
                      </div>
                    </td>
                    <td className={missed ? undefined : 'faint'}>{missed ?? '—'}</td>
                    <td>
                      {f.runId ? (
                        <span className="tg-when">
                          <Link to={`/runs/${f.runId}`}>{shortId(f.runId)}</Link>
                          {meta && <StateChip state={meta.display} label={meta.label} small />}
                        </span>
                      ) : (
                        <span className="faint">no run</span>
                      )}
                    </td>
                  </tr>
                );
              })}
            </tbody>
          </table>
        </div>
      )}
      {firings.length > 0 && (
        <div className="card-foot">
          <span>Showing {plural(firings.length, 'firing')}</span>
          {history.hasNextPage && (
            <button
              type="button"
              className="btn"
              disabled={history.isFetchingNextPage}
              onClick={() => {
                void history.fetchNextPage();
              }}
            >
              {history.isFetchingNextPage ? 'Loading…' : 'Load more'}
            </button>
          )}
        </div>
      )}
    </section>
  );
}

function DetailLoading() {
  return (
    <div aria-busy="true" aria-label="Loading trigger" style={{ display: 'flex', flexDirection: 'column', gap: 24 }}>
      <Skeleton width={140} height={14} />
      <Skeleton width="min(520px, 70%)" height={86} radius={12} />
      <Skeleton width="100%" height={320} radius={16} />
    </div>
  );
}

export function TriggerDetailPage() {
  const { triggerId = '' } = useParams();
  const query = useTrigger(triggerId);
  const deleted = useTriggerDeleted(triggerId);
  const toggle = useSetTriggerEnabled();
  const toast = useToast();
  const [firing, setFiring] = useState(false);
  const now = useNow(1000);
  const zone = useMemo(() => browserZone(), []);
  const trigger = query.data;

  if (deleted) {
    return (
      <section className="card empty" role="status" aria-label="Trigger deleted" data-testid="trigger-deleted">
        <h1 className="disp empty__title">This trigger was deleted.</h1>
        <p>Its firing history went with it; the runs it started are still there.</p>
        <div>
          <Link to="/triggers" className="btn">
            Back to triggers
          </Link>
        </div>
      </section>
    );
  }
  if (query.isPending) return <DetailLoading />;
  if (query.isError || !trigger) {
    const missing = query.error instanceof ApiError && (query.error.status === 404 || query.error.status === 400);
    return (
      <ErrorCard
        title={missing ? "This trigger doesn't exist." : "The trigger didn't load."}
        error={query.error}
        onRetry={missing ? undefined : () => void query.refetch()}
      />
    );
  }

  const hookOff = trigger.webhook?.available === false;
  return (
    <>
      <div className="phead">
        <div className="phead__title" style={{ gap: 14 }}>
          <nav aria-label="Breadcrumb" className="crumbs">
            <Link to="/triggers">Triggers</Link>
            <span aria-hidden="true">/</span>
            <span aria-current="page">{trigger.name}</span>
          </nav>
          <div className="meta-row">
            <KindTag kind={trigger.kind} />
            {trigger.enabled ? (
              <StateChip state="succeeded" label="Enabled" />
            ) : (
              <span className="chip s-retry" data-testid="paused-chip">
                <Icon name="pause" size={14} strokeWidth={2} />
                Paused
              </span>
            )}
            <span>
              Starts <Link to={`/workflows/${encodeURIComponent(trigger.workflow.name)}`}>{trigger.workflow.name}</Link>, {workflowTarget(trigger)}
            </span>
            {trigger.description && (
              <>
                <span aria-hidden="true">·</span>
                <span>{trigger.description}</span>
              </>
            )}
          </div>
          <h1 className="disp h-xl">{trigger.name}</h1>
        </div>
        <div className="actions tg-head-actions">
          <button
            type="button"
            className="btn primary"
            aria-expanded={firing}
            disabled={hookOff}
            title={hookOff ? 'Webhooks are off on this deployment.' : undefined}
            onClick={() => {
              setFiring((v) => !v);
            }}
          >
            <Icon name="play" size={14} />
            {trigger.enabled ? 'Fire now' : 'Fire now (paused)'}
          </button>
          <button
            type="button"
            className="btn"
            disabled={toggle.isPending}
            onClick={() => {
              toggle.mutate(
                { id: trigger.id, enabled: !trigger.enabled },
                {
                  onError: (error) => {
                    toast.show({ tone: 'error', message: describeError(error), sticky: false });
                  },
                },
              );
            }}
          >
            <Icon name={trigger.enabled ? 'pause' : 'play'} size={14} strokeWidth={2} />
            {trigger.enabled ? 'Pause' : 'Resume'}
          </button>
          <Link to={`/triggers/${trigger.id}/edit`} className="btn">
            Edit
          </Link>
          <DeleteTriggerButton trigger={trigger} />
        </div>
      </div>

      {firing && (
        <FireNowPanel
          trigger={trigger}
          onClose={() => {
            setFiring(false);
          }}
        />
      )}

      {trigger.cron ? (
        <div className="tg-grid">
          <ScheduleCard trigger={trigger} now={now} zone={zone} />
          <SettingsCard trigger={trigger} zone={zone} />
        </div>
      ) : (
        <>
          <div className="tg-grid tg-grid--even">
            <WebhookCard trigger={trigger} zone={zone} />
            <SigningExample url={`${window.location.origin}/api${trigger.webhook?.path ?? `/hooks/${trigger.id}`}`} />
          </div>
          <SettingsCard trigger={trigger} zone={zone} />
        </>
      )}

      <HistoryCard trigger={trigger} zone={zone} now={now} />
    </>
  );
}
