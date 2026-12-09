import { useQuery } from '@tanstack/react-query';
import { useId, useMemo, useState } from 'react';
import { Link, useNavigate } from 'react-router';
import { ApiError } from '../../api/client';
import { describeError } from '../../api/errors';
import { fetchRunParamsText, type RerunPreview } from '../../api/history';
import { formatJson } from '../../api/rawJson';
import { useRerun, useRerunPreview } from '../../api/rerunQueries';
import type { RunDetail } from '../../api/types';
import { useToast } from '../../components/toastContext';
import { StateChip } from '../../components/ui';
import { shortId } from '../../domain/format';
import { runStateMeta } from '../../domain/taskState';
import { DagView } from '../dag/DagView';
import { Dialog } from '../triggers/Dialog';
import { groupPlan, notAtRestReason, paramsText, planByKey, readParams, PLAN_META, PLAN_ORDER } from './plan';

function newKey(): string {
  const c = globalThis.crypto as Crypto | undefined;
  if (c?.randomUUID) return c.randomUUID();
  return `rerun-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 12)}`;
}

const nf = new Intl.NumberFormat('en-US');
const NONE: ReadonlySet<string> = new Set();
const noop = () => undefined;

function Meter({ label, value, max }: { label: string; value: number; max: number }) {
  const pct = max > 0 ? Math.min(100, Math.max(value > 0 ? 1 : 0, (value / max) * 100)) : 0;
  return (
    <div className="rp-meter">
      <div className="rp-meter__row">
        <span className="label">{label}</span>
        <span>
          <b>{nf.format(value)}</b> of {max > 0 ? nf.format(max) : '—'}
        </span>
      </div>
      <div className={`rp-meter__bar${max > 0 && value > max ? ' is-over' : ''}`}>
        <i style={{ width: `${String(pct)}%` }} />
      </div>
    </div>
  );
}

function PlanBody({ run, preview }: { run: RunDetail; preview: RerunPreview }) {
  const groups = groupPlan(preview);
  const plan = useMemo(() => planByKey(preview), [preview]);
  const [now] = useState(() => Date.now());
  // Big fan-outs are groups here too; they open and close inside the dialog.
  const [open, setOpen] = useState<ReadonlySet<string>>(NONE);
  const toggle = (key: string) => {
    setOpen((prev) => {
      const next = new Set(prev);
      if (next.has(key)) next.delete(key);
      else next.add(key);
      return next;
    });
  };
  return (
    <>
      <div className="rp-figs" data-testid="rerun-counts">
        {PLAN_ORDER.map((p) => (
          <div key={p} className={`rp-fig rp-p-${p.toLowerCase()}`} data-plan={p}>
            <b className="disp">{preview.counts[p]}</b>
            <span>{PLAN_META[p].label}</span>
            <i>{PLAN_META[p].note}</i>
          </div>
        ))}
      </div>
      <div className="rp-plan-graph" aria-label="Plan on the graph">
        <DagView tasks={run.tasks} edges={run.edges} fanOuts={run.fanOuts} selectedKey={preview.fromTask.key} onSelect={noop} now={now} plan={plan} highlighted={NONE} expanded={open} onToggleGroup={toggle} />
      </div>
      <div className="rp-groups">
        {groups.map((g) => (
          <div key={g.plan} className={`rp-grp rp-p-${g.plan.toLowerCase()}`} data-testid={`rerun-group-${g.plan}`}>
            <h4>
              <i aria-hidden="true" />
              {g.label} <span>{g.note}</span>
            </h4>
            {g.tasks.length === 0 ? (
              <span className="muted rp-small">none</span>
            ) : (
              <ul>
                {g.tasks.map((t) => (
                  <li key={t.key} className="mono">
                    {t.key}
                    {g.plan === 'RUN' && <em> was {t.sourceState.toLowerCase().replace(/_/g, ' ')}</em>}
                  </li>
                ))}
              </ul>
            )}
          </div>
        ))}
      </div>
    </>
  );
}

/**
 * "Re-run from here": reads the plan when it opens, shows what is copied, re-run, run again and
 * dropped, and sends one request with the Idempotency-Key made when the dialog opened.
 */
export function RerunDialog({ run, taskKey, onClose }: { run: RunDetail; taskKey: string; onClose: () => void }) {
  const [opened] = useState(newKey);
  const idempotencyKey = opened;
  const preview = useRerunPreview(run.id, taskKey, opened);
  const rerun = useRerun(run.id);
  const navigate = useNavigate();
  const toast = useToast();
  // The source's params as the API wrote them, so the editor never rounds a number.
  const rawParams = useQuery({
    queryKey: ['run-params-text', run.id, opened],
    queryFn: ({ signal }) => fetchRunParamsText(run.id, signal),
    staleTime: Infinity,
    gcTime: 0,
    retry: false,
  });
  const initial = useMemo(
    // Unreadable as text: start from no overrides rather than from numbers that may be rounded.
    () => (typeof rawParams.data === 'string' ? formatJson(rawParams.data) : rawParams.isError ? '{}' : paramsText(run.params)),
    [rawParams.data, rawParams.isError, run.params],
  );
  // null: untouched, the editor shows `initial`.
  const [edited, setEdited] = useState<string | null>(null);
  const text = edited ?? initial;
  const paramsId = useId();
  const parsed = readParams(text, initial);
  const changed = text.trim() !== initial.trim();
  const p = preview.data;

  const submit = () => {
    if (!parsed.ok || rerun.isPending || !p?.allowed || rawParams.isPending) return;
    rerun.mutate(
      { request: { fromTask: taskKey, paramsText: parsed.paramsText }, idempotencyKey },
      {
        onSuccess: (result) => {
          onClose();
          if (result.duplicate) toast.show({ tone: 'success', message: 'That re-run already exists; opening it.' });
          if (result.run.id) void navigate(`/runs/${result.run.id}`);
        },
      },
    );
  };

  const previewMissing = preview.error instanceof ApiError && preview.error.status === 404;
  return (
    <Dialog title={`Re-run from ${taskKey}`} onClose={rerun.isPending ? null : onClose} wide testId="rerun-dialog">
      <div className="rp-dlg-meta">
        <span>
          Source <Link to={`/runs/${run.id}`}>Run {shortId(run.id)}</Link>
        </span>
        <StateChip small state={runStateMeta(run.state).display} label={runStateMeta(run.state).label} />
        <span>
          {run.workflow.name} version {p?.workflow.version ?? run.workflow.version}
        </span>
        {p && p.workflow.latestVersion > p.workflow.version && <span className="muted">latest is version {p.workflow.latestVersion}, not used</span>}
      </div>

      {preview.isPending && (
        <p className="muted" aria-busy="true" style={{ margin: 0 }}>
          Reading the plan…
        </p>
      )}
      {preview.isError && (
        <div className="banner banner--error" role="alert">
          {previewMissing ? 'Re-run is not available for this run: it is unknown or re-run is turned off on this deployment.' : describeError(preview.error)}
        </div>
      )}

      {p && (
        <div className="rp-dlg-body">
          <div className="rp-dlg-main">
            <PlanBody run={run} preview={p} />
          </div>
          <div className="rp-dlg-side">
            <Meter label="Tasks" value={p.size.tasks} max={p.size.maxRunTasks} />
            <Meter label="Edges" value={p.size.edges} max={p.size.maxEdges} />
            <div className="field">
              <label className="field__label" htmlFor={paramsId}>
                Params
              </label>
              <textarea
                id={paramsId}
                className="rp-params mono"
                spellCheck={false}
                rows={Math.min(12, Math.max(3, text.split('\n').length))}
                value={text}
                disabled={rawParams.isPending}
                onChange={(e) => { setEdited(e.target.value); }}
                aria-invalid={!parsed.ok}
              />
              {parsed.ok ? (
                <span className="field__hint">Merged over the source run's params, top-level keys.</span>
              ) : (
                <span className="field__error" role="alert">
                  {parsed.error}
                </span>
              )}
            </div>
            {changed && p.paramsNote && (
              <div className="banner banner--warn" data-testid="rerun-params-note">
                {p.paramsNote.charAt(0).toUpperCase() + p.paramsNote.slice(1)}.
              </div>
            )}
          </div>
        </div>
      )}

      {p && !p.allowed && (
        <div className="banner banner--warn" role="status" data-testid="rerun-not-allowed">
          {p.reason ? p.reason.charAt(0).toUpperCase() + p.reason.slice(1) : 'This re-run is not allowed.'}
        </div>
      )}
      {rerun.isError && (
        <div className="banner banner--error" role="alert" data-testid="rerun-error">
          {describeError(rerun.error)}
        </div>
      )}

      <div className="rp-dlg-foot">
        <span className="muted rp-small">The new run uses the source's version. Pressing twice still makes one run.</span>
        <div className="actions actions--end">
          <button type="button" className="btn ghost" onClick={onClose} disabled={rerun.isPending}>
            Cancel
          </button>
          <button type="button" className="btn primary" onClick={submit} disabled={!p?.allowed || !parsed.ok || rerun.isPending || rawParams.isPending} data-testid="rerun-submit">
            {rerun.isPending ? 'Creating…' : 'Create re-run'}
          </button>
        </div>
      </div>
    </Dialog>
  );
}

/** The "Re-run from here" button of a task drawer: disabled, with the reason, while the run is not at rest. */
export function RerunAction({ run, taskKey }: { run: RunDetail; taskKey: string }) {
  const [open, setOpen] = useState(false);
  const reason = notAtRestReason(run);
  return (
    <div className="rp-rerun-action">
      <button type="button" className="btn" disabled={reason !== null} onClick={() => { setOpen(true); }} aria-describedby={reason ? `rerun-why-${taskKey}` : undefined}>
        Re-run from here
      </button>
      {reason && (
        <span id={`rerun-why-${taskKey}`} className="muted rp-small" data-testid="rerun-disabled-reason">
          {reason}
        </span>
      )}
      {open && <RerunDialog run={run} taskKey={taskKey} onClose={() => { setOpen(false); }} />}
    </div>
  );
}
