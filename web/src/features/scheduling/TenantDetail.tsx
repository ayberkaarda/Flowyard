import { Link } from 'react-router';
import { useRuns } from '../../api/queries';
import { Icon } from '../../components/icons';
import { Skeleton, StateChip } from '../../components/ui';
import { clock, shortId } from '../../domain/format';
import { isTerminalRunState, runStateMeta } from '../../domain/taskState';
import { tenantColor, type Palette } from './palette';
import { PriorityBadge } from './TenantBadge';
import { DEFAULT_PRIORITY, formatCount, tasksLeft, type TenantRow } from './view';

/** The selected tenant's available tasks per priority lane, and what priority does and does not do. */
export function PriorityLanes({ row, palette }: { row: TenantRow; palette: Palette }) {
  const lanes = row.view?.lanes ?? [];
  const total = row.view?.available ?? 0;
  const max = Math.max(1, ...lanes.map((l) => l.available));
  const top = lanes.find((l) => l.available > 0);
  const lowest = lanes.length > 1 ? lanes[lanes.length - 1] : undefined;
  const higher = lanes.slice(0, -1).map((l) => l.priority);
  return (
    <section className="card sc-lanes" aria-label={`Priorities of ${row.tenant}`}>
      <div className="sc-lanes__head">
        <h2 className="disp">{row.tenant} · available by priority</h2>
        <span className="sc-sub" style={{ fontSize: 13 }}>
          {lanes.length === 0
            ? 'nothing available'
            : `${formatCount(total, row.view?.availableCapped)} available in ${String(lanes.length)} ${lanes.length === 1 ? 'lane' : 'lanes'}`}
        </span>
      </div>
      {lanes.length === 0 ? (
        <p className="sc-note">{row.view && row.view.running > 0 ? `Everything ${row.tenant} has ready is running.` : `${row.tenant} has no tasks ready right now.`}</p>
      ) : (
        <div style={{ display: 'flex', flexDirection: 'column' }}>
          {lanes.map((lane) => (
            <div key={lane.priority} className="sc-lane" data-testid="priority-lane">
              <span className="sc-lane__p">
                Priority {lane.priority}
                {lane.priority === DEFAULT_PRIORITY && <span> default</span>}
              </span>
              <div className="sc-bar">
                <span style={{ width: `${String((lane.available / max) * 100)}%`, background: tenantColor(palette, row.tenant) }} />
              </div>
              <span className="sc-lane__v">{formatCount(lane.available, lane.capped)}</span>
            </div>
          ))}
        </div>
      )}
      <div className="within">
        <Icon name="info" size={16} strokeWidth={1.8} />
        <span>
          {top ? `${row.tenant}'s next slot takes priority ${String(top.priority)} first, oldest first within a priority. ` : `${row.tenant}'s next slot takes its highest priority first, oldest first within a priority. `}
          {lowest && higher.length > 0 && `Priority ${String(lowest.priority)} waits until ${higher.join(' and ')} ${higher.length === 1 ? 'is' : 'are'} empty. `}
          <b>It never moves {row.tenant} ahead of another tenant.</b>
        </span>
      </div>
    </section>
  );
}

/** Open runs of the selected tenant, from its newest runs. */
export function OpenRuns({ tenant }: { tenant: string }) {
  const runs = useRuns(null, 0, tenant);
  const open = (runs.data?.items ?? []).filter((r) => !isTerminalRunState(r.state));
  const href = `/runs?tenant=${encodeURIComponent(tenant)}`;
  return (
    <section className="card sc-runs" aria-label={`Runs of ${tenant}`}>
      <div className="card-head">
        <h2>Open runs of {tenant}</h2>
        <span className="grow" />
        <Link to={href} style={{ fontWeight: 600 }}>
          All runs of {tenant}
        </Link>
      </div>
      {runs.isPending || runs.isPlaceholderData ? (
        <div style={{ padding: 16, display: 'flex', flexDirection: 'column', gap: 12 }} aria-busy="true">
          <Skeleton width="80%" height={14} />
          <Skeleton width="60%" height={14} />
        </div>
      ) : runs.isError ? (
        <p className="sc-note" style={{ padding: 16 }}>
          The runs of {tenant} didn&apos;t load.
        </p>
      ) : open.length === 0 ? (
        <p className="sc-note" style={{ padding: 16 }}>
          No open runs of {tenant} among its latest runs.
        </p>
      ) : (
        <div className="table-wrap">
          <table className="rt">
            <thead>
              <tr>
                <th scope="col">Run</th>
                <th scope="col">Priority</th>
                <th scope="col">Status</th>
                <th scope="col" className="num">
                  Tasks left
                </th>
              </tr>
            </thead>
            <tbody>
              {open.map((run) => {
                const meta = runStateMeta(run.state);
                return (
                  <tr key={run.id} style={{ cursor: 'default' }}>
                    <td>
                      <div className="sc-two">
                        <b style={{ fontSize: 14 }}>{run.workflowName}</b>
                        <span className="sc-sub">
                          <Link to={`/runs/${run.id}`}>{shortId(run.id)}</Link> · {clock(run.createdAt).slice(0, 5)}
                        </span>
                      </div>
                    </td>
                    <td>
                      <PriorityBadge priority={run.priority ?? DEFAULT_PRIORITY} />
                    </td>
                    <td>
                      <StateChip state={meta.display} label={meta.label} small />
                    </td>
                    <td className="num">{tasksLeft(run.taskCounts).toLocaleString('en-US')}</td>
                  </tr>
                );
              })}
            </tbody>
          </table>
        </div>
      )}
    </section>
  );
}
