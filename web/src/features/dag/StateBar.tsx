import type { DisplayState } from '../../domain/taskState';

/** Bar segments, finished work first. */
const BAR_ORDER: readonly DisplayState[] = ['succeeded', 'running', 'retry', 'ready', 'pending', 'dead', 'upstream', 'cancelled'];

/** A thin bar split by state, each segment as wide as its count. */
export function StateBar({ counts }: { counts: Partial<Record<DisplayState, number>> }) {
  return (
    <span className="gbar" aria-hidden="true">
      {BAR_ORDER.filter((s) => (counts[s] ?? 0) > 0).map((s) => (
        <i key={s} className={`s-${s}`} style={{ flex: `${counts[s] ?? 0} 1 0` }} />
      ))}
    </span>
  );
}
