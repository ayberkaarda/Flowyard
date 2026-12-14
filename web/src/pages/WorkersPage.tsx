import { useCallback, useMemo, useState, type ReactNode } from 'react';
import { Link, useLocation, useSearchParams } from 'react-router';
import { describeError } from '../api/errors';
import { useWorkers, WORKERS_POLL_MS, type WorkersSnapshot } from '../api/workers';
import { ErrorCard } from '../components/ErrorCard';
import { Icon } from '../components/icons';
import { Skeleton } from '../components/ui';
import { clock } from '../domain/format';
import { HandlersCard } from '../features/workers/HandlersCard';
import { SlotsStage } from '../features/workers/SlotsStage';
import { ago, number } from '../features/workers/stage';
import { announcement, filterRows, isOld, workersScreen, type WorkerFilter, type WorkersView } from '../features/workers/view';
import { WorkerList } from '../features/workers/WorkerList';
import { useNow } from '../hooks/useNow';
import '../features/scheduling/scheduling.css';
import '../features/workers/workers.css';

/** Above this many workers the list can be searched by id. */
const SEARCH_ABOVE = 10;

function Figure({ value, of, label, tone }: { value: string; of?: string; label: string; tone?: string }) {
  return (
    <>
      <div className="stat__num disp">
        <span className={tone}>{value}</span>
        {of !== undefined && <span className="stat__of">/{of}</span>}
      </div>
      <span className="label stat__label">{label}</span>
    </>
  );
}

/** The header's numbers. After a failed read they are the last ones known, and lose their colour. */
function Figures({ view, receivedAt, elapsed, stale }: { view: WorkersView; receivedAt: number; elapsed: number; stale: boolean }) {
  const { live } = view.counts.byState;
  const lost = view.counts.lostWorkers;
  const { covered, items } = view.handlers;
  return (
    <div className="stats wk-stats">
      <div className="stat" data-testid="stat-live">
        <Figure
          value={number(live)}
          label={`${view.truncated ? 'listed ' : ''}live ${live === 1 ? 'worker' : 'workers'}${stale ? ' at the last read' : ''}`}
          tone={stale ? undefined : live > 0 ? 'stat__accent' : 'wk-none'}
        />
      </div>
      {view.rows.length > 0 && (
        <div className="stat" data-testid="stat-lost">
          <Figure value={number(lost)} label="lost" tone={!stale && lost > 0 ? 'stat__accent--warn' : undefined} />
        </div>
      )}
      {live > 0 && items.length > 0 && (
        <a className="stat wk-statlink" href="#handlers" data-testid="stat-handlers">
          <Figure
            value={number(covered)}
            of={number(items.length)}
            label={`handlers on every ${view.truncated ? 'listed ' : ''}worker`}
            tone={!stale && covered < items.length ? 'stat__accent--warn' : undefined}
          />
        </a>
      )}
      <div className="sc-sampled" data-testid="workers-read">
        <span className={`sc-live${stale ? ' sc-live--stale' : ''}`}>
          <i aria-hidden="true" />
          Read {ago(elapsed)}
        </span>
        <span className="label stat__label">
          {clock(receivedAt)} · every {WORKERS_POLL_MS / 1000} s
        </span>
      </div>
    </div>
  );
}

function LoadingWorkers() {
  return (
    <div className="wk-loading" aria-busy="true" aria-label="Loading workers" role="group">
      <div className="stage">
        <Skeleton width="min(420px, 80%)" height={36} radius={10} />
        <Skeleton width="100%" height={24} radius={6} />
        <div style={{ display: 'flex', gap: 8 }}>
          <Skeleton width={96} height={36} radius={999} />
          <Skeleton width={96} height={36} radius={999} />
        </div>
      </div>
      <div className="card" style={{ padding: '0 16px' }}>
        {Array.from({ length: 4 }, (_, i) => (
          <div key={i} className="wk-loading__row">
            <Skeleton width={170} height={14} />
            <Skeleton width={84} height={24} radius={999} />
            <span className="wk-w">
              <Skeleton width={160} height={10} radius={999} />
            </span>
            <span className="grow wk-w" />
            <span className="wk-w">
              <Skeleton width={72} height={14} />
            </span>
          </div>
        ))}
      </div>
    </div>
  );
}

function Unsupported() {
  return (
    <section className="card empty" aria-label="Workers are not listed">
      <h2 className="disp empty__title">This API can&apos;t list workers.</h2>
      <p style={{ maxWidth: 720 }}>
        It is older than this dashboard. Your workers still claim and run tasks. Update the API to see them here; until then a run shows which worker
        holds each task.
      </p>
      <div>
        <Link to="/runs" className="btn">
          Open runs
        </Link>
      </div>
    </section>
  );
}

function NoWorkers() {
  return (
    <section className="card empty" aria-label="No workers">
      <h2 className="disp empty__title">No workers yet.</h2>
      <p style={{ maxWidth: 720 }}>
        No worker is registered. Runs still start, and their tasks wait as Ready until a worker claims them. A worker shows up here within seconds of
        starting.
      </p>
      <code className="mono">docker compose up -d worker</code>
      <p className="faint" style={{ fontSize: 13, maxWidth: 720 }}>
        Workers older than this API do not report themselves. They appear here only while they run a task.
      </p>
    </section>
  );
}

/** Says what changed between two reads, and nothing on an ordinary one. */
function Announcer({ view }: { view: WorkersView }) {
  const [said, setSaid] = useState({ view, text: '', times: 0 });
  if (said.view !== view) {
    const text = announcement(said.view, view);
    setSaid(text === null ? { ...said, view } : { view, text, times: said.times + 1 });
  }
  return (
    <p className="sr-only" role="status" data-testid="workers-announcer">
      {/* A new element each time: the same sentence twice in a row is news twice. */}
      <span key={said.times}>{said.text}</span>
    </p>
  );
}

/** Marks the history entries the search field writes itself. */
const TYPED = { typed: true };

/**
 * The text of the search field, with `?worker=` in the address following it. The field cannot live in the address: the
 * router applies a navigation after the keystroke is over, which moves the caret and drops letters typed in between.
 * A link that brings another `?worker=` sets the field.
 */
function useWorkerSearch() {
  const [params, setParams] = useSearchParams();
  const location = useLocation();
  const typed = (location.state as Partial<typeof TYPED> | null)?.typed === true;
  const asked = params.get('worker') ?? '';
  const [search, setText] = useState(asked);
  const [seen, setSeen] = useState(location.key);
  if (location.key !== seen) {
    setSeen(location.key);
    if (!typed) setText(asked);
  }
  const setSearch = useCallback(
    (next: string) => {
      setText(next);
      setParams(
        (prev) => {
          const out = new URLSearchParams(prev);
          if (next) out.set('worker', next);
          else out.delete('worker');
          return out;
        },
        { replace: true, state: TYPED },
      );
    },
    [setParams],
  );
  return { search, setSearch };
}

/** The list, the handlers beside it, and what the two filter together. */
function Workers({ view, elapsed }: { view: WorkersView; elapsed: number }) {
  const { search, setSearch } = useWorkerSearch();
  const [searched, setSearched] = useState(search !== '');
  const [filter, setFilter] = useState<WorkerFilter>('all');
  const [without, setWithout] = useState<string | null>(null);
  const [page, setPage] = useState(0);

  const rows = useMemo(() => filterRows(view.rows, { filter, search, without }), [view.rows, filter, search, without]);

  const showWithout = useCallback(
    (name: string) => {
      setFilter('all');
      setSearch('');
      setWithout(name);
      setPage(0);
    },
    [setSearch],
  );

  return (
    <div className="wk-split">
      <WorkerList
        rows={rows}
        counts={view.counts}
        query={{ filter, search, without }}
        page={page}
        // Stays while it is in use, also when the last letter is deleted.
        searchable={view.counts.total > SEARCH_ABOVE || search !== '' || searched}
        truncated={view.truncated}
        elapsed={elapsed}
        onFilter={(next) => {
          setFilter(next);
          setPage(0);
        }}
        onSearch={(next) => {
          setSearched(true);
          setSearch(next);
          setPage(0);
        }}
        onClearWithout={() => {
          setWithout(null);
          setPage(0);
        }}
        onClearAll={() => {
          setFilter('all');
          setWithout(null);
          setSearch('');
          setPage(0);
        }}
        onPage={setPage}
      />
      {view.handlers.items.length > 0 && (
        <HandlersCard handlers={view.handlers} truncated={view.truncated} onShow={showWithout} />
      )}
    </div>
  );
}

/** `error`: why the latest read failed, null when it did not. */
function Screen({ snapshot, view, error }: { snapshot: WorkersSnapshot; view: WorkersView; error: Error | null }) {
  const now = useNow(1000);
  const elapsed = Math.max(0, now - snapshot.receivedAt);
  const stale = isOld(error !== null, elapsed);
  return (
    <>
      <PageHead>
        <Figures view={view} receivedAt={snapshot.receivedAt} elapsed={elapsed} stale={stale} />
      </PageHead>
      <Announcer view={view} />
      {stale && (
        <div className="banner banner--error" role="alert" data-testid="workers-stale">
          <Icon name="warning" size={16} strokeWidth={1.8} />
          <span>
            {error ? describeError(error) : 'No newer answer has come in.'} Showing the workers as of {clock(snapshot.receivedAt)}; the page keeps trying.
          </span>
        </div>
      )}
      {view.rows.length === 0 ? (
        <NoWorkers />
      ) : (
        <>
          <SlotsStage view={view} elapsed={elapsed} stale={stale} />
          <Workers view={view} elapsed={elapsed} />
        </>
      )}
    </>
  );
}

function PageHead({ children }: { children?: ReactNode }) {
  return (
    <div className="phead">
      <div className="phead__title">
        <h1 className="disp h-l">Workers</h1>
        <p>Workers claim ready tasks and run them. Any worker can claim any task.</p>
      </div>
      {children}
    </div>
  );
}

export function WorkersPage() {
  const workers = useWorkers({ poll: true });
  const { data } = workers;
  // Without data every retry starts as "pending" again: keep the error on screen until a read works.
  const [error, setError] = useState<Error | null>(null);
  if (workers.error && workers.error !== error) setError(workers.error);
  const failed = workers.isError || (data === undefined && error !== null);
  const screen = useMemo(() => workersScreen({ data, failed }), [data, failed]);

  if (screen.kind === 'list' || screen.kind === 'empty') {
    return data ? <Screen snapshot={data} view={screen.view} error={workers.error} /> : null;
  }
  return (
    <>
      <PageHead />
      {screen.kind === 'loading' && <LoadingWorkers />}
      {screen.kind === 'unsupported' && <Unsupported />}
      {screen.kind === 'failed' && <ErrorCard title="Workers didn't load." error={error} onRetry={() => void workers.refetch()} />}
    </>
  );
}
