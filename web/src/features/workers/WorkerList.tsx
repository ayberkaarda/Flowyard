import { useEffect, useRef, type ReactNode } from 'react';
import type { WorkerState } from '../../api/workers';
import { Icon, type IconName } from '../../components/icons';
import { SrOnly } from '../../components/ui';
import { duration } from '../../domain/format';
import { ago, number } from './stage';
import { filterOptions, type RowQuery, type WorkerCounts, type WorkerFilter, type WorkerRow } from './view';
import { WorkerKind } from './WorkerKind';
import './workers.css';

export const PAGE_SIZE = 25;
/** Up to this many slots are drawn as dots, more as a bar. */
const MAX_DOTS = 16;

const STATE_META: Record<WorkerState, { label: string; tone: string; icon: IconName }> = {
  live: { label: 'Live', tone: 's-succeeded', icon: 'heartbeat' },
  lost: { label: 'Lost', tone: 's-retry', icon: 'lost' },
  ended: { label: 'Ended', tone: 's-cancelled', icon: 'stopped' },
  unregistered: { label: 'Unregistered', tone: 's-pending', icon: 'unregistered' },
};

function WorkerChip({ state, small = false }: { state: WorkerState; small?: boolean }) {
  const { label, tone, icon } = STATE_META[state];
  return (
    <span className={`chip ${tone}${small ? ' chip--sm' : ''}`}>
      <Icon name={icon} size={small ? 14 : 16} strokeWidth={1.8} />
      {label}
    </span>
  );
}

/** One warning at most: a shared id first, then what the worker lacks. */
function Warning({ row }: { row: WorkerRow }) {
  if (row.duplicateId) {
    return (
      <span className="wk-warn">
        <Icon name="copy" size={14} />
        <span>{row.processes === 2 ? 'Two' : number(row.processes)} processes use this id</span>
      </span>
    );
  }
  if (row.lackCount === 0) return null;
  const rest = row.lackCount - row.lacks.length;
  const names = row.lacks.join(', ') + (rest > 0 ? ` and ${number(rest)} more` : '');
  return (
    <span className="wk-warn">
      <Icon name="warning" size={14} />
      {row.lackCount === 1 ? (
        <span>
          Lacks <span className="mono">{names}</span>
        </span>
      ) : (
        <span title={names}>
          Lacks {number(row.lackCount)} handlers<SrOnly>: {names}</SrOnly>
        </span>
      )}
    </span>
  );
}

function Tasks({ count, note }: { count: number; note: string }) {
  return (
    <>
      <span className="wk-slots">
        <span>
          <b>{number(count)}</b> {count === 1 ? 'task' : 'tasks'}
        </span>
      </span>
      <span className="sub">{note}</span>
    </>
  );
}

function SlotDrawing({ running, slots }: { running: number; slots: number }) {
  const busy = Math.min(running, slots);
  if (slots > MAX_DOTS) {
    return (
      <span className="bar" aria-hidden="true">
        <span style={{ width: `${String((busy / slots) * 100)}%` }} />
      </span>
    );
  }
  return (
    <span className="strip" aria-hidden="true">
      {Array.from({ length: slots }, (_, i) => (
        <i key={i} className={i < busy ? 's-running' : 's-pending'} />
      ))}
    </span>
  );
}

function Slots({ row }: { row: WorkerRow }) {
  const { state, runningTasks: running, concurrency: slots } = row;
  if (state === 'lost' || state === 'ended') {
    if (running === null) return <span className="faint">tasks not counted</span>;
    if (running === 0) return <span className="faint">{state === 'lost' ? 'no tasks held' : 'no tasks'}</span>;
    if (row.countedWith !== null) return <Tasks count={running} note={`counted with the ${row.countedWith} process`} />;
    // Then the task runs again or, after its last attempt, goes to the dead letters.
    return <Tasks count={running} note={running === 1 ? 'held until its lease ends' : 'held until their leases end'} />;
  }
  if (running === null) {
    return (
      <>
        <span className="wk-slots">
          <span>
            <b>?</b>/{slots === null ? '?' : number(slots)}
            <SrOnly> slots busy</SrOnly>
          </span>
        </span>
        <span className="sub">not counted</span>
      </>
    );
  }
  if (slots === null) return <Tasks count={running} note="slots unknown" />;
  // The count goes by id, so it is never drawn as the load of one of the processes.
  if (row.duplicateId) return <Tasks count={running} note={row.processes === 2 ? 'both processes together' : `all ${number(row.processes)} processes together`} />;
  return (
    <>
      <span className="wk-slots">
        <SlotDrawing running={running} slots={slots} />
        <span>
          <b>{number(running)}</b>/{number(slots)}
          <SrOnly> slots busy</SrOnly>
        </span>
      </span>
      {row.full && <span className="sub">all slots busy</span>}
    </>
  );
}

/** `narrow`: the line under the worker on a small screen, where "never" needs its verb. */
function lastHeard(row: WorkerRow, elapsed: number, narrow: boolean): ReactNode {
  if (row.state === 'unregistered') return <span className="faint">{narrow ? 'never reported' : 'never'}</span>;
  if (row.state === 'ended') {
    return <span className="faint">stopped{row.endedAgoMillis !== null && <> <span className="wk-age">{ago(row.endedAgoMillis + elapsed)}</span></>}</span>;
  }
  if (row.lastSeenAgoMillis === null) return <span className="faint">unknown</span>;
  return <span className={row.state === 'lost' ? 'wk-silent' : undefined}>{ago(row.lastSeenAgoMillis + elapsed)}</span>;
}

function Row({ row, elapsed }: { row: WorkerRow; elapsed: number }) {
  return (
    <tr className={row.state === 'ended' ? 'wk-off' : undefined} data-worker-id={row.workerId} data-state={row.state}>
      <td>
        <div className="wk-cell">
          <span className="mono wk-id">{row.workerId}</span>
          <WorkerKind workerId={row.workerId} entry={row} />
          {row.handlersCut > 0 && (
            <span className="sub">
              {number(row.handlers.length)} handlers listed, +{number(row.handlersCut)} more
            </span>
          )}
          <Warning row={row} />
          <span className="wk-nw">
            <WorkerChip state={row.state} small />
            <span className="sub">{lastHeard(row, elapsed, true)}</span>
          </span>
        </div>
      </td>
      <td className="wk-w">
        <WorkerChip state={row.state} />
      </td>
      <td className="wk-slotcol">
        <div className="wk-cell">
          <Slots row={row} />
        </div>
      </td>
      <td className="wk-w num">
        {row.state === 'live' && row.upMillis !== null ? (
          duration(Math.max(1000, row.upMillis + elapsed))
        ) : (
          <span className="faint">
            <span aria-hidden="true">—</span>
            <SrOnly>unknown</SrOnly>
          </span>
        )}
      </td>
      <td className="wk-w num">{lastHeard(row, elapsed, false)}</td>
    </tr>
  );
}

/** The handler filter, as a note that can be taken away. It takes the focus when it appears. */
function WithoutNote({ name, onClear }: { name: string; onClear: () => void }) {
  const note = useRef<HTMLDivElement>(null);
  useEffect(() => {
    note.current?.focus();
  }, [name]);
  return (
    <div ref={note} className="wk-without" tabIndex={-1} role="group" aria-label={`Only workers without ${name}`}>
      <span>
        Without <span className="mono">{name}</span>
      </span>
      <button type="button" className="btn ghost btn--compact" onClick={onClear}>
        Clear
      </button>
    </div>
  );
}

export interface WorkerListProps {
  /** Already filtered. */
  rows: WorkerRow[];
  counts: WorkerCounts;
  query: RowQuery;
  page: number;
  searchable: boolean;
  truncated: boolean;
  elapsed: number;
  onFilter: (filter: WorkerFilter) => void;
  onSearch: (search: string) => void;
  onClearWithout: () => void;
  onClearAll: () => void;
  onPage: (page: number) => void;
}

function showing(first: number, onPage: number, matching: number, total: number): string {
  if (matching <= PAGE_SIZE) return `Showing ${number(matching)} of ${number(total)}.`;
  return `Showing ${number(first + 1)}–${number(first + onPage)} of ${number(matching)}.`;
}

/** The workers with what each is doing: which one is missing, which one is full. */
export function WorkerList({
  rows,
  counts,
  query,
  page: wanted,
  searchable,
  truncated,
  elapsed,
  onFilter,
  onSearch,
  onClearWithout,
  onClearAll,
  onPage,
}: WorkerListProps) {
  const table = useRef<HTMLTableElement>(null);
  /** For controls that go away when they are used: the focus moves on to the list, and the list into view. */
  const focusTable = () => {
    table.current?.focus({ preventScroll: true });
    const card = table.current?.closest('section');
    if (card && card.getBoundingClientRect().top < 0) card.scrollIntoView({ block: 'start' });
  };
  // The list can get shorter between two reads: stay on a page that exists.
  const page = Math.min(wanted, Math.max(0, Math.ceil(rows.length / PAGE_SIZE) - 1));
  const first = page * PAGE_SIZE;
  const visible = rows.slice(first, first + PAGE_SIZE);
  return (
    <section className="card wk-listcard" aria-label="Worker list">
      <div className="card-head">
        <div className="seg" role="group" aria-label="Filter by state">
          {filterOptions(counts, query.filter).map((f) => (
            <button
              key={f.id}
              type="button"
              aria-pressed={query.filter === f.id}
              aria-label={f.id === 'full' ? `Full, every slot busy, ${number(f.count)}` : `${f.label}, ${number(f.count)}`}
              onClick={() => {
                onFilter(f.id);
              }}
            >
              {f.label}
              <b>{number(f.count)}</b>
            </button>
          ))}
        </div>
        {query.without !== null && (
          <WithoutNote
            name={query.without}
            onClear={() => {
              onClearWithout();
              focusTable();
            }}
          />
        )}
        {searchable && (
          <>
            <span className="grow wk-w" />
            <label className="wk-search">
              <Icon name="search" />
              <SrOnly>Find a worker by id</SrOnly>
              <input
                type="search"
                placeholder="Worker id"
                value={query.search}
                onChange={(e) => {
                  onSearch(e.target.value);
                }}
              />
            </label>
          </>
        )}
      </div>
      {truncated && (
        <div className="wk-note">
          <div className="banner banner--info" data-testid="workers-truncated">
            <Icon name="info" size={16} strokeWidth={1.8} />
            <span>
              The API lists at most 500 workers, and at most 100 of one credential, live ones first. This list and the totals above leave the rest out.
            </span>
          </div>
        </div>
      )}
      <div className="table-wrap">
        <table ref={table} className="rt wk-table" aria-label="Workers" tabIndex={-1}>
          <thead>
            <tr>
              <th scope="col">Worker</th>
              <th scope="col" className="wk-w">
                State
              </th>
              <th scope="col" className="wk-slothead">
                Slots
              </th>
              <th scope="col" className="num wk-w">
                Up for
              </th>
              <th scope="col" className="num wk-w">
                Last heard
              </th>
            </tr>
          </thead>
          <tbody>
            {visible.map((row) => (
              <Row key={row.key} row={row} elapsed={elapsed} />
            ))}
            {visible.length === 0 && (
              <tr>
                <td colSpan={5}>
                  <div className="wk-nomatch">
                    No workers match.
                    <button
                      type="button"
                      className="btn ghost btn--compact"
                      onClick={() => {
                        onClearAll();
                        focusTable();
                      }}
                    >
                      Clear
                    </button>
                  </div>
                </td>
              </tr>
            )}
          </tbody>
        </table>
      </div>
      <div className="card-foot">
        <span>{showing(first, visible.length, rows.length, counts.total)} Lost and ended workers leave after 15 minutes.</span>
        {rows.length > PAGE_SIZE && (
          <div className="actions">
            {page > 0 && (
              <button
                type="button"
                className="btn ghost"
                onClick={() => {
                  onPage(page - 1);
                  focusTable();
                }}
              >
                Previous {PAGE_SIZE}
              </button>
            )}
            {first + PAGE_SIZE < rows.length && (
              <button
                type="button"
                className="btn"
                onClick={() => {
                  onPage(page + 1);
                  focusTable();
                }}
              >
                Next {PAGE_SIZE}
              </button>
            )}
          </div>
        )}
      </div>
    </section>
  );
}
