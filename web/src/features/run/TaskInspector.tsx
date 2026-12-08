import { useState } from 'react';
import { Link } from 'react-router';
import { describeError } from '../../api/errors';
import { useRequeue, useTask } from '../../api/queries';
import type { AttemptSummary, RunDetail, RunTask } from '../../api/types';
import { compactJson } from '../../components/json';
import { Icon } from '../../components/icons';
import { useToast } from '../../components/toastContext';
import { StateChip, StateDot } from '../../components/ui';
import { attemptNo, clock, secondsLeft, shortId } from '../../domain/format';
import { DISPLAY_STATE_META, displayStateOf } from '../../domain/taskState';
import { backoffSecondsLeft, leaseView } from '../../lease/lease';
import { attemptSpanMs, outcomeView, seconds } from './attempts';

function LeaseBlock({ task, now }: { task: RunTask; now: number }) {
  const lease = leaseView(task, now);
  if (!lease) return null;
  const pct = Math.round(lease.fraction * 100);
  return (
    <>
      <div className="countdown">
        <div className="disp countdown__num" data-testid="lease-seconds">
          {lease.seconds} s
        </div>
        <div className="countdown__text">
          <b>{lease.expired ? 'lease ran out' : 'left on the lease'}</b>
          <span>
            {task.leaseRenewedAt ? `Last heartbeat ${clock(task.leaseRenewedAt)}. ` : ''}
            Lease runs until {clock(task.leaseUntil)}.
          </span>
        </div>
      </div>
      <div
        className={`bar${lease.expired ? ' bar--expired' : ''}`}
        role="img"
        aria-label={`${lease.seconds} of ${Math.round(lease.totalMs / 1000)} seconds left on the lease`}
      >
        <div style={{ width: `${pct}%` }} />
      </div>
    </>
  );
}

const REASONS: Record<string, string> = {
  HANDLER_ERROR: 'The handler threw an error.',
  ATTEMPT_TIMEOUT: 'The attempt ran past its timeout.',
};

function describeAttempt(a: AttemptSummary, live: boolean, now: number, startedAt: string | null, hasChip: boolean): string | null {
  if (a.reason === 'LEASE_EXPIRED') {
    return `No heartbeat after ${clock(a.lastTs)}, so the lease ran out and the reaper put the task back in the queue.`;
  }
  if (live) return `Running for ${secondsLeft(Math.max(0, now - Date.parse(a.firstTs ?? startedAt ?? '')) || 0)} s.`;
  const span = attemptSpanMs(a);
  const reason = a.reason ? (REASONS[a.reason] ?? null) : null;
  if (span !== null && span >= 10) return `Ran ${seconds(span)}.${reason ? ` ${reason}` : ''}`;
  return reason ?? (hasChip ? null : a.lastTs ? `Last line ${clock(a.lastTs)}.` : null);
}

function AttemptList({ attempts, task, now }: { attempts: AttemptSummary[]; task: RunTask; now: number }) {
  const display = displayStateOf(task, now);
  const queued = (display === 'ready' || display === 'retry') && task.attempt >= 1;
  return (
    <ol className="attempts" aria-label="Attempts">
      {queued && (
        <li className="att">
          <span className="no">{attemptNo(task.attempt + 1)}</span>
          <div className="att__body">
            <div className="att__top">
              <b>Queued</b>
              <StateChip state={display} small />
            </div>
            <div className="att__desc">
              {display === 'retry'
                ? `Available at ${clock(task.availableAt)}, then any worker with a free slot can claim it.`
                : 'Waits for any worker with a free slot.'}
            </div>
          </div>
        </li>
      )}
      {attempts.map((a, i) => {
        const latest = i === 0;
        const outcome = outcomeView(a, latest, task.state, task.maxAttempts);
        const live = latest && task.state === 'RUNNING';
        const description = describeAttempt(a, live, now, task.startedAt, outcome !== null);
        const who = [a.workerId, a.firstTs ? `${live ? 'claimed ' : ''}${clock(a.firstTs)}` : null].filter(Boolean).join(' · ');
        return (
          <li key={a.attempt} className="att">
            <span className={`no${latest && !queued ? '' : ' old'}`}>{attemptNo(a.attempt)}</span>
            <div className="att__body">
              <div className="att__top">
                <b>{who || `Attempt ${a.attempt}`}</b>
                {outcome ? (
                  <StateChip state={outcome.display} label={outcome.label} small />
                ) : (
                  a.lastTs && <span className="faint" style={{ fontSize: 13 }}>ended {clock(a.lastTs)}</span>
                )}
              </div>
              {description && <div className="att__desc">{description}</div>}
            </div>
          </li>
        );
      })}
    </ol>
  );
}

function RequeueConfirm({ task, run, onDone }: { task: RunTask; run: RunDetail; onDone: () => void }) {
  const requeue = useRequeue();
  const toast = useToast();
  const downstream = run.tasks.filter((t) => t.state === 'UPSTREAM_FAILED').map((t) => t.key);
  return (
    <div className="confirm" role="alertdialog" aria-labelledby="rq-title" aria-describedby="rq-desc">
      <h3 id="rq-title" className="disp">
        Requeue {task.key}?
      </h3>
      <p id="rq-desc">
        It goes back to Ready with {task.maxAttempts} new attempts and the same idempotency key.
        {downstream.length > 0 && ` ${downstream.join(', ')} move from Upstream failed back to Pending.`}
      </p>
      <div className="actions actions--end">
        <button type="button" className="btn ghost" onClick={onDone}>
          Keep it here
        </button>
        <button
          type="button"
          className="btn primary"
          disabled={requeue.isPending}
          onClick={() => {
            requeue.mutate(task.id, {
              onSuccess: () => {
                toast.show({ tone: 'success', message: `Requeued. ${task.key} is ready again.` });
                onDone();
              },
              onError: (error) => {
                toast.show({ tone: 'error', message: describeError(error), sticky: false });
              },
            });
          }}
        >
          {requeue.isPending ? 'Requeueing…' : 'Requeue task'}
        </button>
      </div>
    </div>
  );
}

export function TaskInspector({ run, task, now, onClose }: { run: RunDetail; task: RunTask; now: number; onClose: () => void }) {
  const detail = useTask(task.id);
  const [confirming, setConfirming] = useState(false);
  const display = displayStateOf(task, now);
  const parents = run.edges.filter((e) => e.child === task.key).map((e) => run.tasks.find((t) => t.key === e.parent)).filter((t): t is RunTask => !!t);
  const backoff = backoffSecondsLeft(task.availableAt, now);
  const attempts = detail.data?.attempts ?? [];
  const idempotencyKey = detail.data?.idempotencyKey ?? task.idempotencyKey;

  return (
    <section className="card inspector" aria-label="Selected task" data-testid="inspector">
      <div className="inspector__head">
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 12 }}>
          <span className="label">Selected task</span>
          <button type="button" className="btn ghost btn--icon btn--sm" aria-label="Close task details" onClick={onClose}>
            <Icon name="close" />
          </button>
        </div>
        <div className="inspector__name">
          <h2 className="disp">{task.key}</h2>
          <StateChip state={display} />
        </div>
        <p className="muted">
          Handler <span className="mono">{task.handler}</span>
          {task.workerId && task.state === 'RUNNING' && <> · on {task.workerId}</>} · attempt {Math.max(task.attempt, 1)} of {task.maxAttempts}
        </p>
      </div>

      {display === 'running' && <LeaseBlock task={task} now={now} />}

      {display === 'retry' && (
        <div className="countdown">
          <div className="disp countdown__num">{backoff ?? 0} s</div>
          <div className="countdown__text">
            <b>until attempt {task.attempt + 1} can be claimed</b>
            <span>backoff, available at {clock(task.availableAt)}</span>
          </div>
        </div>
      )}

      {display === 'dead' && (
        <div className="countdown">
          <div className="disp countdown__num">
            {task.attempt}
            <span className="stat__of">/{task.maxAttempts}</span>
          </div>
          <div className="countdown__text">
            <b>attempts used</b>
            <span>moved to dead letters{task.updatedAt ? ` at ${clock(task.updatedAt)}` : ''}</span>
          </div>
        </div>
      )}

      {display === 'succeeded' && (
        <div className="countdown">
          <div className="disp countdown__num">
            {attemptNo(task.attempt)}
          </div>
          <div className="countdown__text">
            <b>{task.attempt <= 1 ? 'succeeded on the first attempt' : `succeeded on attempt ${task.attempt}`}</b>
            <span>{task.updatedAt ? `finished ${clock(task.updatedAt)}` : DISPLAY_STATE_META.succeeded.cue}</span>
          </div>
        </div>
      )}

      {display === 'upstream' && (
        <div className="callout">
          <b>Blocked upstream</b>
          <span>A task this one depends on is dead. Requeue it from Dead letters and this task returns to Pending.</span>
        </div>
      )}

      {display === 'pending' && (
        <div className="callout">
          <b>Waiting for its inputs</b>
          <span>It becomes ready once every task it depends on has succeeded.</span>
        </div>
      )}

      {task.error && display !== 'succeeded' && <pre className="err">{task.error}</pre>}

      {(attempts.length > 0 || task.attempt >= 1) && <AttemptList attempts={attempts} task={task} now={now} />}

      <dl className="kv">
        {idempotencyKey && (
          <>
            <dt>Idempotency key</dt>
            <dd className="mono">{idempotencyKey}</dd>
          </>
        )}
        {detail.data?.input !== undefined && detail.data.input !== null && (
          <>
            <dt>Input</dt>
            <dd className="mono">{compactJson(detail.data.input)}</dd>
          </>
        )}
        {display === 'succeeded' && detail.data?.output !== undefined && detail.data.output !== null && (
          <>
            <dt>Output</dt>
            <dd className="mono">{compactJson(detail.data.output)}</dd>
          </>
        )}
        {parents.length > 0 && (
          <>
            <dt>Depends on</dt>
            <dd style={{ display: 'flex', flexWrap: 'wrap', gap: '6px 14px' }}>
              {parents.map((p) => (
                <span key={p.key} style={{ display: 'inline-flex', alignItems: 'center', gap: 8 }}>
                  <StateDot state={displayStateOf(p, now)} size={22} ring={2} glyph={11} />
                  {p.key}
                </span>
              ))}
            </dd>
          </>
        )}
      </dl>

      {display === 'dead' &&
        (confirming ? (
          <RequeueConfirm
            task={task}
            run={run}
            onDone={() => {
              setConfirming(false);
            }}
          />
        ) : (
          <div className="actions" style={{ marginTop: 'auto' }}>
            <button
              type="button"
              className="btn primary"
              onClick={() => {
                setConfirming(true);
              }}
            >
              Requeue
            </button>
            <Link to="/dead-letters" className="btn">
              Open in dead letters
            </Link>
          </div>
        ))}
      {display !== 'dead' && (
        <div className="actions" style={{ marginTop: 'auto' }}>
          <button
            type="button"
            className="btn ghost"
            onClick={() => {
              void navigator.clipboard.writeText(task.id).catch(() => undefined);
            }}
            title={`Task ${shortId(task.id)}`}
          >
            Copy task id
          </button>
        </div>
      )}
    </section>
  );
}
