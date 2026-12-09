import { useCallback, useEffect, useMemo, useState } from 'react';
import { Link, useNavigate, useParams, useSearchParams } from 'react-router';
import { ApiError } from '../api/client';
import { describeError } from '../api/errors';
import { useRun, useStartRun } from '../api/queries';
import type { RunDetail, RunTask } from '../api/types';
import { ErrorCard } from '../components/ErrorCard';
import { useToast } from '../components/toastContext';
import { Skeleton, Stat, StateChip, StateDot } from '../components/ui';
import { clock, elapsedClock, shortId } from '../domain/format';
import { DISPLAY_STATES, DISPLAY_STATE_META, displayStateOf, isTerminalRunState, runStateMeta } from '../domain/taskState';
import { ChaosPanel } from '../features/chaos/ChaosPanel';
import { StartedBy } from '../features/triggers/StartedBy';
import { DagView } from '../features/dag/DagView';
import { openedGroups, toggleGroup } from '../features/dag/expandedGroups';
import { CancelRunButton } from '../features/run/CancelRun';
import { LiveLog } from '../features/run/LiveLog';
import { runNarrative } from '../features/run/narrative';
import { TaskInspector } from '../features/run/TaskInspector';
import { useNow } from '../hooks/useNow';

/** The task worth looking at first: something running, then trouble, then the first stop. */
function pickTask(run: RunDetail): RunTask | undefined {
  const order = ['RUNNING', 'DEAD', 'READY', 'PENDING'];
  for (const state of order) {
    const hit = run.tasks.find((t) => t.state === state && (state !== 'READY' || t.attempt >= 1));
    if (hit) return hit;
  }
  return run.tasks[run.tasks.length - 1];
}

function LoadingRun({ id }: { id: string }) {
  return (
    <div aria-busy="true" style={{ display: 'flex', flexDirection: 'column', gap: 24 }}>
      <div style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
        <Skeleton width={120} height={14} />
        <Skeleton width="min(560px, 70%)" height={86} radius={12} />
      </div>
      <div className="stage" style={{ height: 420, position: 'relative' }}>
        {[0, 1, 2, 3, 4, 5, 6].map((col) =>
          [0, 1, 2].slice(0, col % 3 === 1 ? 2 : 3).map((row) => (
            <Skeleton
              key={`${col}-${row}`}
              width={46}
              height={46}
              radius={999}
              style={{ position: 'absolute', left: 77 + col * 145, top: 120 + row * 96 + (col % 3 === 1 ? 48 : 0) }}
            />
          )),
        )}
      </div>
      <span className="muted" style={{ fontSize: 13 }}>
        Loading run {shortId(id)}…
      </span>
    </div>
  );
}

function Legend({ run, now }: { run: RunDetail; now: number }) {
  const counts = useMemo(() => {
    const out: Record<string, number> = {};
    for (const t of run.tasks) {
      const d = displayStateOf(t, now);
      out[d] = (out[d] ?? 0) + 1;
    }
    return out;
  }, [run.tasks, now]);
  return (
    <ul className="legend" aria-label="Task states">
      {DISPLAY_STATES.map((state) => (
        <li key={state} className="lg">
          <StateDot state={state} size={26} ring={2} glyph={13} />
          {DISPLAY_STATE_META[state].label} <b>{counts[state] ?? 0}</b>
        </li>
      ))}
    </ul>
  );
}

export function RunDetailPage() {
  const { runId = '' } = useParams();
  const run = useRun(runId);
  const [params, setParams] = useSearchParams();
  const navigate = useNavigate();
  const startRun = useStartRun();
  const toast = useToast();
  const data = run.data;
  const terminal = data ? isTerminalRunState(data.state) : false;
  const now = useNow(250, !!data && !terminal);

  const [opened, setOpened] = useState(() => ({ runId, groups: openedGroups(runId) }));
  const groups = opened.runId === runId ? opened.groups : openedGroups(runId);
  const onToggleGroup = useCallback(
    (fanOutKey: string) => {
      setOpened({ runId, groups: toggleGroup(runId, fanOutKey) });
    },
    [runId],
  );

  const requested = params.get('task');
  const selected = data && requested ? (data.tasks.find((t) => t.key === requested) ?? null) : null;

  // First visit: open the most telling task so the inspector and log have something to say.
  useEffect(() => {
    if (!data || requested !== null) return;
    const pick = pickTask(data);
    if (pick) setParams({ task: pick.key }, { replace: true });
  }, [data, requested, setParams]);

  const select = useCallback(
    (key: string | null) => {
      setParams(key ? { task: key } : { task: '' }, { replace: true });
    },
    [setParams],
  );
  const onSelect = useCallback(
    (key: string) => {
      select(key === requested ? null : key);
    },
    [select, requested],
  );

  /** Closes the inspector and puts focus back on the stop it was opened from. */
  const closeInspector = useCallback(
    (key: string) => {
      select(null);
      requestAnimationFrame(() => {
        const node = [...document.querySelectorAll<HTMLElement>('[data-task-key]')].find((el) => el.dataset.taskKey === key);
        // A child inside a closed group has no stop of its own: focus the group instead.
        const fanOut = data?.tasks.find((t) => t.key === key)?.fanOut?.key;
        const group = fanOut ? [...document.querySelectorAll<HTMLElement>('button[data-fanout-key]')].find((el) => el.dataset.fanoutKey === fanOut) : undefined;
        (node ?? group)?.focus();
      });
    },
    [select, data],
  );

  useEffect(() => {
    if (!selected) return undefined;
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') closeInspector(selected.key);
    };
    document.addEventListener('keydown', onKey);
    return () => {
      document.removeEventListener('keydown', onKey);
    };
  }, [selected, closeInspector]);

  if (run.isPending) return <LoadingRun id={runId} />;
  if (run.isError || !data) {
    const missing = run.error instanceof ApiError && (run.error.status === 404 || run.error.status === 400);
    return (
      <ErrorCard
        title={missing ? "This run doesn't exist." : "The run didn't load."}
        error={run.error}
        onRetry={missing ? undefined : () => void run.refetch()}
      />
    );
  }

  const meta = runStateMeta(data.state);
  const total = data.tasks.length;
  const done = data.tasks.filter((t) => t.state === 'SUCCEEDED').length;
  const started = Date.parse(data.createdAt);
  const end = data.finishedAt ? Date.parse(data.finishedAt) : now;
  const workers = new Set(data.tasks.map((t) => t.workerId).filter(Boolean)).size;
  const story = runNarrative(data, now);

  return (
    <>
      <div className="phead">
        <div className="phead__title" style={{ gap: 14 }}>
          <nav aria-label="Breadcrumb" className="crumbs">
            <Link to="/runs">Runs</Link>
            <span aria-hidden="true">/</span>
            <span aria-current="page">Run {shortId(data.id)}</span>
          </nav>
          <div className="meta-row">
            <StateChip state={meta.display} label={meta.label} />
            <span>Version {data.workflow.version}</span>
            <span aria-hidden="true">·</span>
            <span>Started {clock(data.createdAt)}</span>
            {data.finishedAt && (
              <>
                <span aria-hidden="true">·</span>
                <span>Finished {clock(data.finishedAt)}</span>
              </>
            )}
          </div>
          {data.trigger && <StartedBy trigger={data.trigger} />}
          <h1 className="disp h-xl">{data.workflow.name}</h1>
        </div>
        <div className="stats">
          <Stat value={done} of={total} label="tasks done" accent testId="stat-done" />
          <Stat value={elapsedClock(Math.max(0, end - started))} label={terminal ? 'took' : 'elapsed'} />
          <Stat value={workers} label={workers === 1 ? 'worker involved' : 'workers involved'} />
          <div className="run-actions">
            <div className="run-actions__row">
              <CancelRunButton run={data} />
              <button
                type="button"
                className="btn"
                disabled={startRun.isPending}
                onClick={() => {
                  startRun.mutate(
                    { workflow: data.workflow.name, version: data.workflow.version },
                    {
                      onSuccess: (next) => {
                        void navigate(`/runs/${next.id}`);
                      },
                      onError: (error) => {
                        toast.show({ tone: 'error', message: describeError(error), sticky: false });
                      },
                    },
                  );
                }}
              >
                Run again
              </button>
            </div>
            <Link to={`/workflows/${encodeURIComponent(data.workflow.name)}?v=${data.workflow.version}`} className="btn ghost">
              View definition
            </Link>
          </div>
        </div>
      </div>

      <section className="stage" aria-label="Task graph">
        <div className="stage__head">
          <h2 className="disp" data-testid="run-headline">
            {story.headline}
          </h2>
          <p>{story.body}</p>
        </div>
        <DagView
          tasks={data.tasks}
          edges={data.edges}
          fanOuts={data.fanOuts}
          expanded={groups}
          onToggleGroup={onToggleGroup}
          selectedKey={selected?.key ?? null}
          onSelect={onSelect}
          now={now}
        />
        <Legend run={data} now={now} />
      </section>

      <ChaosPanel run={data} selectedKey={selected?.key ?? null} now={now} />

      {selected ? (
        <div className="split">
          <TaskInspector
            key={`inspector-${selected.id}`}
            run={data}
            task={selected}
            now={now}
            onClose={() => {
              closeInspector(selected.key);
            }}
          />
          <LiveLog key={`log-${selected.id}`} task={selected} now={now} />
        </div>
      ) : (
        <section className="card empty" aria-label="No task selected" style={{ minHeight: 0, padding: 28 }}>
          <p>Pick a stop on the graph to see its attempts, its lease and its live log.</p>
        </section>
      )}
    </>
  );
}
