import type { HistoryEntry } from '../../api/history';
import { Icon } from '../../components/icons';
import { changeText, clockMs, kindLabel } from './describe';
import type { HistoryMeta } from './loader';

const nf = new Intl.NumberFormat('en-US');

/** At most this many rows are drawn; the newest are kept. */
const ROWS_MAX = 1000;

/**
 * The stored entries of a history that cannot be folded: its prefix was removed by retention,
 * or a gap ended a replay that was under way. Listed, never replayed.
 */
export function HistoryList({ meta, entries, gap }: { meta: HistoryMeta | null; entries: HistoryEntry[]; gap: boolean }) {
  const removedTo = meta ? meta.firstSeq - 1 : 0;
  const nothingKept = meta ? meta.firstSeq > meta.lastSeq : false;
  const rows = entries.length > ROWS_MAX ? entries.slice(entries.length - ROWS_MAX) : entries;
  return (
    <section className="card rp-list" aria-label="Stored history" data-testid="history-list">
      {gap ? (
        <div className="banner banner--error" role="status" data-testid="history-gap">
          <Icon name="warning" />
          <span>
            Retention removed entries this replay had not read. Replay stopped; the stored entries
            {meta && meta.firstSeq <= meta.lastSeq ? ` from ${nf.format(meta.firstSeq)}` : ''} are listed instead.
          </span>
        </div>
      ) : (
        <div className="banner banner--warn" role="status" data-testid="history-pruned">
          <Icon name="history" />
          <span>
            {nothingKept
              ? 'Every entry of this history was removed by retention.'
              : `Entries 1 to ${nf.format(removedTo)} were removed by retention. The rest can be listed, not replayed.`}
          </span>
        </div>
      )}
      {rows.length > 0 && (
        <div className="table-wrap">
          <table className="rp-tbl">
            <thead>
              <tr>
                <th className="num">Entry</th>
                <th className="num">Change</th>
                <th>Kind</th>
                <th>Task</th>
                <th>What</th>
                <th>Time</th>
              </tr>
            </thead>
            <tbody>
              {rows.map((e) => (
                <tr key={e.seq}>
                  <td className="num mono">{nf.format(e.seq)}</td>
                  <td className="num mono">{nf.format(e.tx)}</td>
                  <td>{kindLabel(e)}</td>
                  <td className="mono">{e.taskKey ?? ''}</td>
                  <td>{changeText(e)}</td>
                  <td className="mono">{clockMs(e.ts)}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </section>
  );
}

/** A run without history: created before history recording existed. */
export function NoHistory() {
  return (
    <section className="card rp-list" aria-label="No history" data-testid="history-unrecorded">
      <div className="banner" role="status">
        <Icon name="history" />
        <span>No history recorded for this run. Runs started before history recording existed have none.</span>
      </div>
    </section>
  );
}
