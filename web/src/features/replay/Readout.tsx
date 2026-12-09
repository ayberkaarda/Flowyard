import type { HistoryEntry } from '../../api/history';
import { StateChip } from '../../components/ui';
import { displayStateOf, runStateMeta, type TaskState } from '../../domain/taskState';
import { causeText, changeText, clockMs, kindLabel, outcomeText, sinceStart } from './describe';
import type { Tx } from './timeline';

function TaskStateChip({ state, attempt }: { state: TaskState; attempt: number }) {
  return <StateChip small state={displayStateOf({ state, attempt, availableAt: null })} />;
}

/** One entry as the readout shows it: kind, task, from -> to, attempt, worker, cause, outcome, lease, error. */
export function EntryRow({ entry, selected, onSelect }: { entry: HistoryEntry; selected: boolean; onSelect: (key: string) => void }) {
  const key = entry.taskKey;
  return (
    <li className={`rp-ent${selected ? ' rp-ent--sel' : ''}`} data-testid="replay-entry" data-kind={entry.kind}>
      <span className="rp-ent__n mono" title={`Entry ${String(entry.seq)}`}>
        #{entry.seq}
      </span>
      <div className="rp-ent__body">
        <div className="rp-ent__k">
          <span className="label">{kindLabel(entry)}</span>
          {key && (
            <button type="button" className="linkbtn mono" onClick={() => { onSelect(key); }} aria-pressed={selected}>
              {key}
            </button>
          )}
          {entry.kind === 'TASK_STATE' ? (
            <span className="rp-arrow">
              {entry.data.previousState && <TaskStateChip state={entry.data.previousState} attempt={entry.data.attempt} />}
              {entry.data.previousState && <span aria-label="to">→</span>}
              <TaskStateChip state={entry.data.state} attempt={entry.data.attempt} />
            </span>
          ) : entry.kind === 'RUN_STATE' ? (
            <StateChip small state={runStateMeta(entry.data.state).display} label={`Run ${runStateMeta(entry.data.state).label.toLowerCase()}`} />
          ) : (
            <span className="rp-ent__what">{changeText(entry)}</span>
          )}
        </div>
        {entry.kind === 'TASK_STATE' && (
          <>
            <span className="rp-ent__sub">
              Attempt {entry.data.attempt}
              {entry.data.workerId ? ` · ${entry.data.workerId}` : ''}
            </span>
            {entry.data.attemptEnded && (
              <span
                className={`rp-ent__out${entry.data.attemptEnded.outcome === 'RETRY' || entry.data.attemptEnded.outcome === 'DEAD' ? ' rp-ent__out--bad' : ''}`}
                data-testid="replay-outcome"
              >
                {outcomeText(entry.data.attemptEnded)}
              </span>
            )}
            {entry.data.leaseUntil && <span className="rp-ent__sub">Lease until {clockMs(entry.data.leaseUntil)}, as set at this change</span>}
            {entry.data.state === 'READY' && entry.data.attempt >= 1 && entry.data.availableAt && (
              <span className="rp-ent__sub">Available at {clockMs(entry.data.availableAt)}, as set at this change</span>
            )}
            {entry.data.error && (
              <details className="rp-det">
                <summary>Error{entry.data.errorTruncated ? ' (cut to 4,000 characters)' : ''}</summary>
                <pre className="err" data-testid="replay-error">
                  {entry.data.error}
                </pre>
              </details>
            )}
          </>
        )}
        {entry.kind === 'FAN_OUT_EXPANDED' && entry.data.tasks.length > 0 && (
          <span className="rp-ent__sub">
            {entry.data.tasks
              .slice(0, 6)
              .map((t) => t.key)
              .join(', ')}
            {entry.data.tasks.length > 6 ? ` and ${String(entry.data.tasks.length - 6)} more` : ''}
          </span>
        )}
        {entry.cause && <span className="rp-ent__cause">Changed {causeText(entry.cause)}</span>}
      </div>
    </li>
  );
}

/** Position N / last, its time (absolute and from the run's start) and every entry of its transaction. */
export function Readout({
  tx,
  last,
  start,
  selectedKey,
  onSelect,
}: {
  tx: Tx | undefined;
  last: number;
  start: string | null;
  selectedKey: string | null;
  onSelect: (key: string) => void;
}) {
  if (!tx) {
    return (
      <section className="card rp-readout" aria-label="Change">
        <div className="rp-readout__head">
          <span className="label">Loading this change…</span>
        </div>
      </section>
    );
  }
  const rel = sinceStart(tx.ts, start);
  return (
    <section className="card rp-readout" aria-label={`Change ${String(tx.tx)} of ${String(last)}`} data-testid="replay-readout">
      <div className="rp-readout__head">
        <span className="label">
          Change {tx.tx} of {last}
        </span>
        <h3 className="disp" data-testid="replay-time">
          {clockMs(tx.ts)}
        </h3>
        <span className="muted rp-small">
          {rel ? `${rel} · ` : ''}
          {tx.entries.length} {tx.entries.length === 1 ? 'entry' : 'entries'}
        </span>
      </div>
      <ol className="rp-ents">
        {tx.entries.map((entry) => (
          <EntryRow key={entry.seq} entry={entry} selected={!!entry.taskKey && entry.taskKey === selectedKey} onSelect={onSelect} />
        ))}
      </ol>
    </section>
  );
}
