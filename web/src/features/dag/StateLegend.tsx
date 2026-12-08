import { TASK_STATES, TASK_STATE_META } from '../../domain/taskState';
import type { TaskState } from '../../domain/taskState';
import { StateGlyph } from '../../components/StateGlyph';

interface StateLegendProps {
  /** Optional per-state counts, e.g. from the graph currently on screen. */
  counts?: Partial<Record<TaskState, number>>;
}

export function StateLegend({ counts }: StateLegendProps) {
  return (
    <ul className="state-legend" aria-label="Task state legend">
      {TASK_STATES.map((state) => {
        const meta = TASK_STATE_META[state];
        return (
          <li key={state} className="state-legend__item" data-state={state}>
            <StateGlyph state={state} size={14} />
            <div className="state-legend__text">
              <span className="state-legend__label" style={{ color: `var(${meta.token})` }}>
                {meta.label}
                {counts && <span className="state-legend__count">{counts[state] ?? 0}</span>}
              </span>
              <span className="state-legend__description">{meta.description}</span>
            </div>
          </li>
        );
      })}
    </ul>
  );
}
