import type { CSSProperties, ReactNode } from 'react';
import { DISPLAY_STATE_META, type DisplayState } from '../domain/taskState';
import { StateGlyph } from './icons';

export function StateChip({
  state,
  label,
  small = false,
}: {
  state: DisplayState;
  label?: string;
  small?: boolean;
}) {
  return (
    <span className={`chip s-${state}${small ? ' chip--sm' : ''}`}>
      <StateGlyph state={state} size={small ? 14 : 16} />
      {label ?? DISPLAY_STATE_META[state].label}
    </span>
  );
}

/** Filled state disc with its glyph (legend, inspector, dead-letter rows). */
export function StateDot({ state, size = 26, ring = 2, glyph }: { state: DisplayState; size?: number; ring?: number; glyph?: number }) {
  return (
    <span
      className={`dot s-${state}`}
      style={{ width: size, height: size, borderWidth: state === 'pending' ? 2 : ring }}
      aria-hidden="true"
    >
      <StateGlyph state={state} size={glyph ?? Math.round(size / 2)} strokeWidth={2.2} />
    </span>
  );
}

/** Big editorial numeral with a quiet label: "3/15 tasks done". */
export function Stat({
  value,
  of,
  label,
  accent = false,
  testId,
}: {
  value: ReactNode;
  of?: ReactNode;
  label: string;
  accent?: boolean;
  testId?: string;
}) {
  return (
    <div className="stat" data-testid={testId}>
      <div className="stat__num disp">
        <span className={accent ? 'stat__accent' : undefined}>{value}</span>
        {of !== undefined && <span className="stat__of">/{of}</span>}
      </div>
      <span className="label stat__label">{label}</span>
    </div>
  );
}

export function LiveDot({ children, tone = 'live' }: { children: ReactNode; tone?: 'live' | 'paused' }) {
  return (
    <span className={`live live--${tone}`}>
      <i aria-hidden="true" />
      {children}
    </span>
  );
}

export function Skeleton({ width, height, radius, style }: { width: number | string; height: number; radius?: number; style?: CSSProperties }) {
  return <span className="sk" aria-hidden="true" style={{ display: 'block', width, height, borderRadius: radius ?? 8, ...style }} />;
}

/** Visually hidden text for screen readers. */
export function SrOnly({ children }: { children: ReactNode }) {
  return <span className="sr-only">{children}</span>;
}
