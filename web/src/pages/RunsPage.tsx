import { useMemo, useState } from 'react';
import { Link, useNavigate, useSearchParams } from 'react-router';
import { RUNS_PAGE_SIZE, useRuns, useWorkflows } from '../api/queries';
import { useSchedulingOverview, useTenantWeights } from '../api/scheduling';
import type { RunSummary } from '../api/types';
import { ErrorCard } from '../components/ErrorCard';
import { Icon } from '../components/icons';
import { StartRunPanel } from '../components/StartRunPanel';
import { Skeleton, Stat, StateChip } from '../components/ui';
import { clock, duration, plural, shortId } from '../domain/format';
import { ENGINE_STATE_ORDER, displayStateOf, isTerminalRunState, runStateMeta, type TaskState } from '../domain/taskState';
import { useNow } from '../hooks/useNow';
import type { Palette } from '../features/scheduling/palette';
import { PriorityBadge, TenantLink } from '../features/scheduling/TenantBadge';
import { useTenantPalette } from '../features/scheduling/useTenantPalette';
import { DEFAULT_PRIORITY } from '../features/scheduling/view';

const FILTERS = [
  { id: 'ALL', label: 'All' },
  { id: 'RUNNING', label: 'Running' },
  { id: 'FAILED', label: 'Failed' },
  { id: 'SUCCEEDED', label: 'Succeeded' },
  { id: 'CANCELLED', label: 'Cancelled' },
] as const;

type Filter = (typeof FILTERS)[number]['id'];

const MAX_DOTS = 40;

function TaskStrip({ counts }: { counts: Record<string, number> }) {
  const dots: TaskState[] = [];
  for (const state of ENGINE_STATE_ORDER) {
    for (let i = 0; i < (counts[state] ?? 0); i++) dots.push(state);
  }
  const shown = dots.slice(0, MAX_DOTS);
  return (
    <span className="strip" aria-hidden="true">
      {shown.map((state, i) => (
        <i key={i} className={`s-${displayStateOf({ state, attempt: 0 })}`} />
      ))}
      {dots.length > MAX_DOTS && <span className="faint">+{dots.length - MAX_DOTS}</span>}
    </span>
  );
}

function taskNote(run: RunSummary): string | null {
  const c = run.taskCounts;
  if ((c.DEAD ?? 0) > 0) return plural(c.DEAD ?? 0, 'task') + ' dead';
  if (run.state === 'CANCELLED') return 'cancelled';
  if ((c.UPSTREAM_FAILED ?? 0) > 0) return `${c.UPSTREAM_FAILED ?? 0} blocked upstream`;
  return null;
}

function RunRow({ run, now, palette }: { run: RunSummary; now: number; palette: Palette }) {
  const navigate = useNavigate();
  const meta = runStateMeta(run.state);
  const total = Object.values(run.taskCounts).reduce((a, b) => a + b, 0);
  const done = run.taskCounts.SUCCEEDED ?? 0;
  const started = Date.parse(run.createdAt);
  const ended = run.finishedAt ? Date.parse(run.finishedAt) : isTerminalRunState(run.state) ? NaN : now;
  const note = taskNote(run);
  const href = `/runs/${run.id}`;
  return (
    <tr
      data-run-id={run.id}
      onClick={(e) => {
        if ((e.target as HTMLElement).closest('a')) return;
        void navigate(href);
      }}
    >
      <td>
        <div className="wf">
          <b>{run.workflowName}</b>
          <span>
            Run {shortId(run.id)} · v{run.workflowVersion}
          </span>
        </div>
      </td>
      <td>{run.tenant ? <TenantLink tenant={run.tenant} palette={palette} /> : <span className="faint">—</span>}</td>
      <td>
        <PriorityBadge priority={run.priority ?? DEFAULT_PRIORITY} bare />
      </td>
      <td>
        <StateChip state={meta.display} label={meta.label} />
      </td>
      <td>
        <div className="tasks">
          <div>
            <TaskStrip counts={run.taskCounts} />
            <span>
              {done}/{total}
            </span>
          </div>
          {note && <span className="sub">{note}</span>}
        </div>
      </td>
      <td className="num">{clock(run.createdAt)}</td>
      <td className="num">{Number.isFinite(ended) ? duration(ended - started) : '—'}</td>
      <td style={{ textAlign: 'right' }}>
        <Link to={href} aria-label={`Open run ${shortId(run.id)} of ${run.workflowName}`} style={{ fontWeight: 600 }}>
          Open
        </Link>
      </td>
    </tr>
  );
}

function LoadingRows() {
  return (
    <div aria-busy="true" aria-label="Loading runs" style={{ padding: '0 16px' }}>
      {Array.from({ length: 6 }, (_, i) => (
        <div key={i} style={{ display: 'flex', alignItems: 'center', gap: 16, padding: '22px 0', borderTop: i ? '1px solid var(--fy-line)' : 0 }}>
          <Skeleton width={160} height={14} />
          <Skeleton width={84} height={24} radius={999} />
          <Skeleton width={220} height={10} radius={999} />
          <span className="grow" />
          <Skeleton width={64} height={14} />
        </div>
      ))}
    </div>
  );
}

/** Tenants to filter by: those with work now, those with a weight, and the one filtered on. */
function useTenantChoices(current: string | null): string[] {
  const overview = useSchedulingOverview();
  const weights = useTenantWeights();
  return useMemo(() => {
    const all = new Set<string>();
    for (const t of overview.data?.tenants ?? []) all.add(t.tenant);
    for (const w of weights.data ?? []) all.add(w.tenant);
    if (current) all.add(current);
    return [...all].sort((a, b) => a.localeCompare(b));
  }, [overview.data, weights.data, current]);
}

export function RunsPage() {
  const [params, setParams] = useSearchParams();
  const tenant = params.get('tenant') || null;
  const [workflow, setWorkflow] = useState<string | null>(null);
  const [filter, setFilter] = useState<Filter>('ALL');
  const [page, setPage] = useState(0);
  const [starting, setStarting] = useState(false);
  const runs = useRuns(workflow, page, tenant);
  const workflows = useWorkflows();
  const tenants = useTenantChoices(tenant);
  const palette = useTenantPalette();
  const setTenant = (next: string | null) => {
    setParams(
      (prev) => {
        const out = new URLSearchParams(prev);
        if (next) out.set('tenant', next);
        else out.delete('tenant');
        return out;
      },
      { replace: true },
    );
    setPage(0);
  };
  const items = useMemo(() => runs.data?.items ?? [], [runs.data]);
  const anyRunning = items.some((r) => !isTerminalRunState(r.state));
  const now = useNow(1000, anyRunning);

  const byState = useMemo(() => {
    const out: Record<string, number> = {};
    for (const r of items) out[r.state] = (out[r.state] ?? 0) + 1;
    return out;
  }, [items]);
  const visible = filter === 'ALL' ? items : items.filter((r) => r.state === filter);
  const total = runs.data?.total ?? 0;
  const empty = runs.isSuccess && total === 0 && !workflow && !tenant;

  return (
    <>
      <div className="phead">
        <div className="phead__title">
          <h1 className="disp h-l">Runs</h1>
          <p>
            {runs.isSuccess
              ? `Latest ${plural(items.length, 'run')}${workflow ? ` of ${workflow}` : ''}${tenant ? ` in tenant ${tenant}` : ''} · updates live`
              : 'Every run, newest first · updates live'}
          </p>
        </div>
        <div className="stats">
          <Stat value={byState.RUNNING ?? 0} label="running now" accent testId="stat-running" />
          <Stat value={byState.SUCCEEDED ?? 0} label="succeeded" />
          <Stat value={byState.FAILED ?? 0} label="failed" />
          <Stat value={byState.CANCELLED ?? 0} label="cancelled" />
          <button
            type="button"
            className="btn primary"
            style={{ marginBottom: 4 }}
            aria-expanded={starting}
            onClick={() => {
              setStarting((v) => !v);
            }}
          >
            <Icon name="plus" />
            Start a run
          </button>
        </div>
      </div>

      {starting && (
        <StartRunPanel
          onClose={() => {
            setStarting(false);
          }}
        />
      )}

      {runs.isError ? (
        <ErrorCard title="Runs didn't load." error={runs.error} onRetry={() => void runs.refetch()} />
      ) : empty ? (
        <section className="card empty" aria-label="No runs">
          <h2 className="disp empty__title">No runs yet.</h2>
          <p>Start one here or from the API; it shows up live.</p>
          <code className="mono">POST /workflows/{workflows.data?.[0]?.name ?? 'etl-nightly'}/runs</code>
          <div>
            <button
              type="button"
              className="btn primary"
              onClick={() => {
                setStarting(true);
              }}
            >
              Start a run
            </button>
          </div>
        </section>
      ) : (
        <section className="card" aria-label="Runs" style={{ overflow: 'hidden' }}>
          <div className="card-head">
            <div className="seg" role="group" aria-label="Filter by state">
              {FILTERS.map((f) => (
                <button
                  key={f.id}
                  type="button"
                  aria-pressed={filter === f.id}
                  onClick={() => {
                    setFilter(f.id);
                  }}
                >
                  {f.label}
                  <b>{f.id === 'ALL' ? items.length : (byState[f.id] ?? 0)}</b>
                </button>
              ))}
            </div>
            <span className="grow" />
            <label className="select">
              Workflow
              <select
                value={workflow ?? ''}
                onChange={(e) => {
                  setWorkflow(e.target.value || null);
                  setPage(0);
                }}
              >
                <option value="">All workflows</option>
                {workflows.data?.map((w) => (
                  <option key={w.name} value={w.name}>
                    {w.name}
                  </option>
                ))}
              </select>
            </label>
            <label className="select">
              Tenant
              <select
                value={tenant ?? ''}
                onChange={(e) => {
                  setTenant(e.target.value || null);
                }}
              >
                <option value="">All tenants</option>
                {tenants.map((t) => (
                  <option key={t} value={t}>
                    {t}
                  </option>
                ))}
              </select>
            </label>
            {(tenant ?? workflow) && (
              <button
                type="button"
                className="btn ghost"
                onClick={() => {
                  setTenant(null);
                  setWorkflow(null);
                }}
              >
                Clear
              </button>
            )}
          </div>
          {runs.isPending ? (
            <LoadingRows />
          ) : (
            <div className="table-wrap">
              <table className="rt">
                <thead>
                  <tr>
                    <th scope="col">Workflow</th>
                    <th scope="col">Tenant</th>
                    <th scope="col">Priority</th>
                    <th scope="col">State</th>
                    <th scope="col">Tasks</th>
                    <th scope="col" className="num">
                      Started
                    </th>
                    <th scope="col" className="num">
                      Duration
                    </th>
                    <th scope="col">
                      <span className="sr-only">Actions</span>
                    </th>
                  </tr>
                </thead>
                <tbody>
                  {visible.map((run) => (
                    <RunRow key={run.id} run={run} now={now} palette={palette} />
                  ))}
                  {visible.length === 0 && (
                    <tr>
                      <td colSpan={8} className="faint" style={{ cursor: 'default' }}>
                        No {filter.toLowerCase()} runs on this page.
                      </td>
                    </tr>
                  )}
                </tbody>
              </table>
            </div>
          )}
          {runs.isSuccess && (
            <div className="card-foot">
              <span>
                {total === 0
                  ? tenant
                    ? `No runs in tenant ${tenant}${workflow ? ` for ${workflow}` : ''} yet.`
                    : 'No runs for this workflow yet.'
                  : `Showing ${page * RUNS_PAGE_SIZE + 1}–${page * RUNS_PAGE_SIZE + items.length} of ${total}`}
              </span>
              <div className="actions">
                {page > 0 && (
                  <button
                    type="button"
                    className="btn ghost"
                    onClick={() => {
                      setPage((p) => p - 1);
                    }}
                  >
                    Newer runs
                  </button>
                )}
                {(page + 1) * RUNS_PAGE_SIZE < total && (
                  <button
                    type="button"
                    className="btn"
                    onClick={() => {
                      setPage((p) => p + 1);
                    }}
                  >
                    Load older runs
                  </button>
                )}
              </div>
            </div>
          )}
        </section>
      )}
    </>
  );
}
