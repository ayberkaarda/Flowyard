import { useState } from 'react';
import { Link } from 'react-router';
import { describeError } from '../api/errors';
import { useDeadLetters, useRequeue, useRun, useTask } from '../api/queries';
import type { DeadLetter } from '../api/types';
import { ErrorCard } from '../components/ErrorCard';
import { compactJson } from '../components/json';
import { Icon } from '../components/icons';
import { useToast } from '../components/toastContext';
import { Skeleton, Stat, StateChip, StateDot } from '../components/ui';
import { attemptNo, clock, plural, shortId } from '../domain/format';
import { attemptSpanMs, outcomeView, seconds } from '../features/run/attempts';

interface Requeued {
  letter: DeadLetter;
  at: string;
}

function firstLine(text: string | null): string {
  return (text ?? '').split('\n')[0] ?? '';
}

function Details({ letter, confirming, onCancel, onRequeued }: { letter: DeadLetter; confirming: boolean; onCancel: () => void; onRequeued: () => void }) {
  const task = useTask(letter.task.id);
  const run = useRun(letter.run.id);
  const requeue = useRequeue();
  const toast = useToast();
  const attempts = task.data?.attempts ?? [];
  const blocked = run.data?.tasks.filter((t) => t.state === 'UPSTREAM_FAILED').map((t) => t.key) ?? [];
  const error = letter.lastError ?? task.data?.error ?? letter.reason;

  return (
    <div className="dl__body">
      <div style={{ flex: '1 1 560px', gap: 18 }}>
        <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
          <h3 className="panel-title">Last error</h3>
          <pre className="err">
            {error ?? 'No error text was recorded.'}
            {`\n  handler ${letter.task.handler} · attempt ${letter.attempts} of ${letter.maxAttempts} · moved ${clock(letter.movedAt)}`}
          </pre>
        </div>
        <div>
          <h3 className="panel-title" style={{ marginBottom: 4 }}>
            Attempt history
          </h3>
          {task.isPending ? (
            <Skeleton width="100%" height={60} />
          ) : attempts.length === 0 ? (
            <p className="muted" style={{ paddingTop: 10 }}>
              {plural(letter.attempts, 'attempt')} used; no per-attempt log was kept.
            </p>
          ) : (
            <ol className="attempts">
              {attempts.map((a, i) => {
                const outcome = outcomeView(a, i === 0, 'DEAD', letter.maxAttempts);
                const span = attemptSpanMs(a);
                const next = attempts[i + 1];
                const gap = next?.lastTs && a.firstTs ? Date.parse(a.firstTs) - Date.parse(next.lastTs) : NaN;
                return (
                  <li key={a.attempt} style={{ listStyle: 'none' }}>
                    <div className={`att${i > 0 ? ' att--tight' : ''}`}>
                      <span className={`no${i > 0 ? ' old' : ''}`}>{attemptNo(a.attempt)}</span>
                      <div className="att__body">
                        <div className="att__top">
                          <b>{[a.workerId, a.firstTs ? clock(a.firstTs) : null, span !== null && span >= 10 ? `ran ${seconds(span)}` : null].filter(Boolean).join(' · ') || `Attempt ${a.attempt}`}</b>
                          {outcome && <StateChip state={outcome.display} label={outcome.label} small />}
                        </div>
                        {a.outcome && !outcome && <div className="att__desc">{a.outcome}</div>}
                      </div>
                    </div>
                    {Number.isFinite(gap) && gap > 0 && <div className="wait">backoff {seconds(gap)}</div>}
                  </li>
                );
              })}
            </ol>
          )}
        </div>
      </div>
      <div style={{ flex: '1 1 440px', gap: 20 }}>
        <dl className="kv">
          <dt>Handler</dt>
          <dd className="mono">{letter.task.handler}</dd>
          {task.data?.input !== undefined && task.data.input !== null && (
            <>
              <dt>Input</dt>
              <dd className="mono">{compactJson(task.data.input)}</dd>
            </>
          )}
          {task.data?.idempotencyKey && (
            <>
              <dt>Idempotency key</dt>
              <dd className="mono">{task.data.idempotencyKey}</dd>
            </>
          )}
          <dt>Run</dt>
          <dd>
            <Link to={`/runs/${letter.run.id}?task=${encodeURIComponent(letter.task.key)}`}>Run {shortId(letter.run.id)}</Link>
          </dd>
          {blocked.length > 0 && (
            <>
              <dt>Blocked</dt>
              <dd style={{ display: 'flex', flexWrap: 'wrap', gap: 6 }}>
                {blocked.map((key) => (
                  <StateChip key={key} state="upstream" label={key} small />
                ))}
              </dd>
            </>
          )}
        </dl>
        {confirming && (
          <div className="confirm" role="alertdialog" aria-labelledby={`rq-${letter.task.id}`} aria-describedby={`rqd-${letter.task.id}`}>
            <h3 id={`rq-${letter.task.id}`} className="disp">
              Requeue {letter.task.key}?
            </h3>
            <p id={`rqd-${letter.task.id}`}>
              It goes back to Ready with {plural(letter.maxAttempts, 'new attempt')} and the same idempotency key, so a
              repeated side effect stays safe.
              {blocked.length > 0 && ` ${blocked.join(' and ')} move from Upstream failed back to Pending.`}
            </p>
            <div className="actions actions--end">
              <button type="button" className="btn ghost" onClick={onCancel}>
                Keep it here
              </button>
              <button
                type="button"
                className="btn primary"
                disabled={requeue.isPending}
                onClick={() => {
                  requeue.mutate(letter.task.id, {
                    onSuccess: (result) => {
                      toast.show({
                        tone: 'success',
                        message: `Requeued. ${letter.task.key} is ready again.`,
                        action: { label: 'Open run', to: `/runs/${result.runId || letter.run.id}?task=${encodeURIComponent(letter.task.key)}` },
                      });
                      onRequeued();
                    },
                    onError: (err) => {
                      toast.show({ tone: 'error', message: describeError(err), sticky: false });
                    },
                  });
                }}
              >
                {requeue.isPending ? 'Requeueing…' : 'Requeue task'}
              </button>
            </div>
          </div>
        )}
      </div>
    </div>
  );
}

function LetterCard({
  letter,
  open,
  confirming,
  onToggle,
  onAskRequeue,
  onCancel,
  onRequeued,
}: {
  letter: DeadLetter;
  open: boolean;
  confirming: boolean;
  onToggle: () => void;
  onAskRequeue: () => void;
  onCancel: () => void;
  onRequeued: () => void;
}) {
  const summary = firstLine(letter.lastError ?? letter.reason);
  return (
    <section className="card dl" aria-label={letter.task.key} data-testid="dead-letter">
      <div className={`dl__row${open ? ' dl__row--open' : ''}`}>
        <StateDot state="dead" size={36} ring={3} glyph={16} />
        <div className="dl__name">
          <span className="disp">{letter.task.key}</span>
          <span>
            {letter.workflow.name} · run {shortId(letter.run.id)} · v{letter.workflow.version}
          </span>
        </div>
        <span className="grow" />
        {!open && summary && <span className="mono dl__err" title={summary}>{summary}</span>}
        <span className="muted">Moved {clock(letter.movedAt)}</span>
        {open && (
          <span className="muted">
            {letter.attempts} of {letter.maxAttempts} attempts
          </span>
        )}
        {!confirming && (
          <button type="button" className="btn" onClick={onAskRequeue}>
            Requeue
          </button>
        )}
        <button
          type="button"
          className="btn ghost btn--icon"
          aria-expanded={open}
          aria-label={`${open ? 'Collapse' : 'Expand'} ${letter.task.key}`}
          onClick={onToggle}
        >
          <Icon name={open ? 'chevronUp' : 'chevronDown'} />
        </button>
      </div>
      {open && <Details letter={letter} confirming={confirming} onCancel={onCancel} onRequeued={onRequeued} />}
    </section>
  );
}

export function DeadLettersPage() {
  const dlq = useDeadLetters();
  const [openId, setOpenId] = useState<string | null | undefined>(undefined);
  const [confirmId, setConfirmId] = useState<string | null>(null);
  const [requeued, setRequeued] = useState<Requeued[]>([]);
  const items = dlq.data?.items ?? [];
  // The newest dead letter opens by itself until the operator picks another.
  const expanded = openId === undefined ? (items[0]?.task.id ?? null) : openId;

  return (
    <>
      <div className="phead">
        <div className="phead__title">
          <h1 className="disp h-l">Dead letters</h1>
          <p>Tasks that failed on their last attempt. Requeue one to give it a fresh set of attempts; its downstream tasks wait for it again.</p>
        </div>
        <div className="stats">
          <Stat value={dlq.data?.total ?? 0} label="waiting" accent />
          <Stat value={requeued.length} label="requeued here" />
        </div>
      </div>

      {dlq.isPending ? (
        <section className="card" aria-busy="true" style={{ padding: 24, display: 'flex', gap: 16, alignItems: 'center' }}>
          <Skeleton width={36} height={36} radius={999} />
          <Skeleton width={220} height={22} />
          <span className="grow" />
          <Skeleton width={120} height={14} />
        </section>
      ) : dlq.isError ? (
        <ErrorCard title="Dead letters didn't load." error={dlq.error} onRetry={() => void dlq.refetch()} />
      ) : items.length === 0 ? (
        <section className="card empty" aria-label="No dead letters">
          <StateDot state="pending" size={56} glyph={22} />
          <h2 className="disp empty__title">Nothing is dead.</h2>
          <p>Tasks land here only after their last attempt fails.</p>
        </section>
      ) : (
        items.map((letter) => (
          <LetterCard
            key={letter.task.id}
            letter={letter}
            open={expanded === letter.task.id}
            confirming={confirmId === letter.task.id}
            onToggle={() => {
              setOpenId(expanded === letter.task.id ? null : letter.task.id);
              if (confirmId === letter.task.id) setConfirmId(null);
            }}
            onAskRequeue={() => {
              setOpenId(letter.task.id);
              setConfirmId(letter.task.id);
            }}
            onCancel={() => {
              setConfirmId(null);
            }}
            onRequeued={() => {
              setConfirmId(null);
              setOpenId(undefined);
              setRequeued((list) => [{ letter, at: new Date().toISOString() }, ...list]);
            }}
          />
        ))
      )}

      {requeued.length > 0 && (
        <>
          <h2 className="disp section-title" style={{ marginTop: 16 }}>
            Requeued just now
          </h2>
          {requeued.map(({ letter, at }) => (
            <section key={`${letter.task.id}-${at}`} className="card dl__row" aria-label={`Requeued ${letter.task.key}`} style={{ padding: '18px 24px' }}>
              <StateDot state="ready" size={36} ring={3} glyph={16} />
              <div className="dl__name">
                <span style={{ fontWeight: 600, fontSize: 16 }}>{letter.task.key}</span>
                <span>
                  {letter.workflow.name} · run {shortId(letter.run.id)} · requeued {clock(at)}
                </span>
              </div>
              <span className="grow" />
              <Link to={`/runs/${letter.run.id}?task=${encodeURIComponent(letter.task.key)}`} style={{ fontWeight: 600 }}>
                Open run
              </Link>
            </section>
          ))}
        </>
      )}
    </>
  );
}
