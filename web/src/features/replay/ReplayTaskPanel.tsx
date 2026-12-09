import { Link } from 'react-router';
import { useTaskLogs } from '../../api/queries';
import type { HistoryEntry } from '../../api/history';
import type { RunDetail } from '../../api/types';
import { Icon } from '../../components/icons';
import { StateChip } from '../../components/ui';
import { shortId } from '../../domain/format';
import { displayStateOf } from '../../domain/taskState';
import type { FoldTask } from './fold';
import { changeText, clockMs } from './describe';
import { RerunAction } from './RerunDialog';

export interface TaskChange {
  tx: number;
  entry: Extract<HistoryEntry, { kind: 'TASK_STATE' }> | null;
  /** The task was created in this transaction (by the run or by its fan-out). */
  created: boolean;
  ts: string;
}

/**
 * The selected task as of the position: its fields from the fold, its own changes (those after
 * the position dimmed) and its log lines up to the position's time for the attempt shown.
 */
export function ReplayTaskPanel({
  run,
  task,
  position,
  ts,
  changes,
  prevTx,
  hasNext,
  onStep,
  onJump,
  onClose,
}: {
  run: RunDetail;
  task: FoldTask;
  position: number;
  ts: string | null;
  changes: TaskChange[];
  /** The task's previous change (null: none). */
  prevTx: number | null;
  /** A later change exists or may lie beyond what is held. */
  hasNext: boolean;
  onStep: (dir: -1 | 1) => void;
  onJump: (tx: number) => void;
  onClose: () => void;
}) {
  const display = displayStateOf({ state: task.state, attempt: task.attempt, availableAt: null }, ts ? Date.parse(ts) : 0);
  const liveTask = run.tasks.find((t) => t.key === task.key);
  const logs = useTaskLogs(task.taskId || liveTask?.id || null);
  const until = ts ? Date.parse(ts) : Infinity;
  const lines = (logs.data ?? []).filter((l) => l.attempt === task.attempt && task.attempt > 0 && Date.parse(l.ts) <= until);
  const copiedFrom = task.copiedFromTaskId ? (liveTask?.copiedFrom ?? (run.rerun ? { runId: run.rerun.sourceRunId, taskId: task.copiedFromTaskId } : null)) : null;

  return (
    <section className="card rp-task" aria-label={`${task.key} as of change ${String(position)}`} data-testid="replay-task">
      <div className="rp-sect">
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 12 }}>
          <span className="label">As of change {position}</span>
          <button type="button" className="btn ghost btn--icon btn--sm" aria-label="Close task details" onClick={onClose}>
            <Icon name="close" />
          </button>
        </div>
        <div className="inspector__name">
          <h2 className="disp">{task.key}</h2>
          <StateChip state={display} />
        </div>
        <dl className="kv">
          <dt>Attempt</dt>
          <dd>{task.attempt > 0 ? `${String(task.attempt)} of ${String(liveTask?.maxAttempts ?? '?')}` : 'not started'}</dd>
          <dt>Worker</dt>
          <dd>{task.workerId ?? 'none'}</dd>
          <dt>Created</dt>
          <dd>change {task.createdTx}</dd>
          <dt>Last change</dt>
          <dd>change {task.lastChangeTx}</dd>
          {copiedFrom && (
            <>
              <dt>Copied from</dt>
              <dd>
                <Link to={`/runs/${copiedFrom.runId}?task=${encodeURIComponent(task.key)}`}>Run {shortId(copiedFrom.runId)}</Link>, output reused
              </dd>
            </>
          )}
        </dl>
        {task.error && task.state !== 'SUCCEEDED' && <pre className="err">{task.error}</pre>}
      </div>
      <div className="rp-sect">
        <h3 className="rp-h4">Changes of this task</h3>
        <ol className="rp-chg">
          {changes.map((c) => (
            <li key={c.tx} className={c.tx === position ? 'is-now' : c.tx > position ? 'is-later' : undefined}>
              <button type="button" className="rp-chg__btn" onClick={() => { onJump(c.tx); }} aria-current={c.tx === position ? 'step' : undefined}>
                <span className="mono rp-chg__n">{c.tx}</span>
                <span>{c.entry ? changeText(c.entry) : 'created'}</span>
                <span className="muted rp-small">{clockMs(c.ts)}</span>
              </button>
            </li>
          ))}
        </ol>
        <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap' }}>
          <button type="button" className="btn rp-btn-sm" disabled={prevTx === null} onClick={() => {
              onStep(-1);
            }}>
            <kbd>[</kbd> Previous change
          </button>
          <button type="button" className="btn rp-btn-sm" disabled={!hasNext} onClick={() => {
              onStep(1);
            }}>
            Next change <kbd>]</kbd>
          </button>
        </div>
      </div>
      {task.attempt > 0 && (
        <div className="rp-sect">
          <h3 className="rp-h4">Log of attempt {task.attempt}, up to this change</h3>
          {lines.length === 0 ? (
            <p className="muted rp-small" style={{ margin: 0 }}>
              {logs.isPending ? 'Loading log…' : 'No lines up to this change.'}
            </p>
          ) : (
            <pre className="rp-log">{lines.map((l) => `${clockMs(l.ts)} ${l.level.padEnd(5)} ${l.message}`).join('\n')}</pre>
          )}
        </div>
      )}
      <div className="rp-sect">
        <RerunAction run={run} taskKey={task.key} />
      </div>
    </section>
  );
}
