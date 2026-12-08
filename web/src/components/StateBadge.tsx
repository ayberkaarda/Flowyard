import type { TaskState } from '../domain/taskState';
import { TASK_STATE_META, stateColors } from '../domain/taskState';
import { StateGlyph } from './StateGlyph';

interface StateBadgeProps {
  state: TaskState;
  /** Compact badges drop the tinted background (used inside graph nodes). */
  variant?: 'pill' | 'inline';
}

export function StateBadge({ state, variant = 'pill' }: StateBadgeProps) {
  const colors = stateColors(state);
  return (
    <span
      className={`state-badge state-badge--${variant}`}
      data-state={state}
      style={{ color: colors.fg, background: variant === 'pill' ? colors.bg : undefined }}
    >
      <StateGlyph state={state} size={12} />
      {TASK_STATE_META[state].label}
    </span>
  );
}
