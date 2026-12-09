import { Link } from 'react-router';
import type { RunDetail } from '../../api/types';
import { Icon } from '../../components/icons';
import { StateChip } from '../../components/ui';
import { clock, shortId } from '../../domain/format';
import { runStateMeta } from '../../domain/taskState';

/** "Re-run of Run 6f0c1a from collect" on a re-run's page. */
export function RerunOf({ run }: { run: RunDetail }) {
  const origin = run.rerun;
  if (!origin) return null;
  return (
    <div className="rp-lineage" data-testid="rerun-of">
      <Icon name="retry" size={15} />
      <span>
        Re-run of <Link to={`/runs/${origin.sourceRunId}`}>Run {shortId(origin.sourceRunId)}</Link> from <b className="mono">{origin.fromTaskKey}</b>
      </span>
      <span className="muted">
        {origin.copied} copied, {origin.rerun} re-run, {origin.run} run again{origin.dropped ? `, ${String(origin.dropped)} dropped` : ''}
      </span>
    </div>
  );
}

/** The newest re-runs of a run, on the source's page. */
export function RerunsList({ run }: { run: RunDetail }) {
  const reruns = run.reruns ?? [];
  if (reruns.length === 0) return null;
  return (
    <section className="card rp-reruns" aria-label="Re-runs of this run" data-testid="reruns">
      <h2 className="panel-title disp">Re-runs</h2>
      <div className="table-wrap">
        <table className="rp-tbl">
          <thead>
            <tr>
              <th>Run</th>
              <th>From</th>
              <th>State</th>
              <th className="num">Created</th>
            </tr>
          </thead>
          <tbody>
            {reruns.map((r) => {
              const meta = runStateMeta(r.state);
              return (
                <tr key={r.runId}>
                  <td>
                    <Link to={`/runs/${r.runId}`}>Run {shortId(r.runId)}</Link>
                  </td>
                  <td className="mono">{r.fromTaskKey}</td>
                  <td>
                    <StateChip small state={meta.display} label={meta.label} />
                  </td>
                  <td className="num">{clock(r.createdAt)}</td>
                </tr>
              );
            })}
          </tbody>
        </table>
      </div>
    </section>
  );
}
