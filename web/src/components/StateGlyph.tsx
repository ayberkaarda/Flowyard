import type { TaskState } from '../domain/taskState';
import { stateColors } from '../domain/taskState';

interface StateGlyphProps {
  state: TaskState;
  size?: number;
}

/**
 * A distinct shape per state, so the palette never depends on hue alone.
 * Drawn on a 16x16 grid with 1.5px strokes.
 */
export function StateGlyph({ state, size = 14 }: StateGlyphProps) {
  const { fg } = stateColors(state);
  return (
    <svg
      className={`state-glyph state-glyph--${state.toLowerCase()}`}
      width={size}
      height={size}
      viewBox="0 0 16 16"
      fill="none"
      stroke={fg}
      strokeWidth={1.5}
      strokeLinecap="round"
      strokeLinejoin="round"
      aria-hidden="true"
      focusable="false"
    >
      {glyphPaths(state, fg)}
    </svg>
  );
}

function glyphPaths(state: TaskState, fg: string) {
  switch (state) {
    case 'PENDING':
      return <circle cx="8" cy="8" r="5.75" strokeDasharray="2.2 2.3" />;
    case 'READY':
      return (
        <>
          <circle cx="8" cy="8" r="5.75" />
          <circle cx="8" cy="8" r="2" fill={fg} stroke="none" />
        </>
      );
    case 'RUNNING':
      return (
        <>
          <circle cx="8" cy="8" r="5.75" opacity="0.3" />
          <path className="state-glyph__spinner" d="M8 2.25a5.75 5.75 0 0 1 5.75 5.75" />
        </>
      );
    case 'SUCCEEDED':
      return (
        <>
          <circle cx="8" cy="8" r="6.5" fill={fg} stroke="none" />
          <path d="M5.25 8.25l1.9 1.9 3.6-3.8" stroke="var(--surface-0)" strokeWidth="1.75" />
        </>
      );
    case 'FAILED_RETRYABLE':
      return (
        <>
          <path d="M13.2 8a5.2 5.2 0 1 1-1.6-3.75" />
          <path d="M12.2 1.9v2.8H9.4" />
        </>
      );
    case 'DEAD':
      return (
        <>
          <circle cx="8" cy="8" r="6.5" fill={fg} stroke="none" />
          <path d="M5.75 5.75l4.5 4.5M10.25 5.75l-4.5 4.5" stroke="var(--surface-0)" strokeWidth="1.75" />
        </>
      );
    case 'CANCELLED':
      return (
        <>
          <circle cx="8" cy="8" r="5.75" />
          <path d="M4 12L12 4" />
        </>
      );
    case 'UPSTREAM_FAILED':
      return (
        <>
          <circle cx="8" cy="8" r="5.75" />
          <path d="M8 10.75V5.5M5.75 7.5L8 5.25l2.25 2.25" />
        </>
      );
  }
}
