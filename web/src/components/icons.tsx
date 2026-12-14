import type { ReactNode } from 'react';
import type { DisplayState } from '../domain/taskState';

/** Glyph paths drawn on a 16-unit grid; every state has its own shape so colour is never the only cue. */
const STATE_PATHS: Record<DisplayState, ReactNode> = {
  succeeded: <path d="M3.6 8.4l2.9 2.9 5.9-6.4" />,
  running: (
    <>
      <circle cx="8" cy="8" r="5" />
      <path d="M8 3a5 5 0 0 1 0 10z" fill="currentColor" stroke="none" />
    </>
  ),
  ready: (
    <>
      <circle cx="8" cy="8" r="5" />
      <circle cx="8" cy="8" r="1.9" fill="currentColor" stroke="none" />
    </>
  ),
  retry: (
    <>
      <path d="M12.7 9.2A4.9 4.9 0 1 1 11.6 4.6" />
      <path d="M12.4 2.4v2.9H9.5" />
    </>
  ),
  pending: <circle cx="8" cy="8" r="5" strokeDasharray="2.4 2.1" />,
  dead: <path d="M4.3 4.3l7.4 7.4M11.7 4.3l-7.4 7.4" />,
  upstream: (
    <>
      <path d="M8 13.4V6.2" />
      <path d="M4.9 9.1 8 6l3.1 3.1" />
      <path d="M3.6 2.7h8.8" />
    </>
  ),
  cancelled: (
    <>
      <circle cx="8" cy="8" r="5" />
      <path d="M4.6 11.4l6.8-6.8" />
    </>
  ),
};

export function StateGlyph({ state, size = 16, strokeWidth = 1.8 }: { state: DisplayState; size?: number; strokeWidth?: number }) {
  return (
    <svg
      width={size}
      height={size}
      viewBox="0 0 16 16"
      fill="none"
      stroke="currentColor"
      strokeWidth={strokeWidth}
      strokeLinecap="round"
      strokeLinejoin="round"
      aria-hidden="true"
      style={{ flex: 'none' }}
    >
      {STATE_PATHS[state]}
    </svg>
  );
}

const ICON_PATHS = {
  search: (
    <>
      <circle cx="7" cy="7" r="4.5" />
      <path d="M10.5 10.5 14 14" />
    </>
  ),
  close: <path d="M4 4l8 8M12 4l-8 8" />,
  plus: <path d="M8 3v10M3 8h10" />,
  chevronDown: <path d="M4 6l4 4 4-4" />,
  chevronUp: <path d="M4 10l4-4 4 4" />,
  chevronRight: <path d="M6 3.5 10.5 8 6 12.5" />,
  check: <path d="M3.2 8.4 6.4 11.4 12.8 4.6" />,
  download: <path d="M8 2.5v7.5M4.8 7 8 10.2 11.2 7M3 13.5h10" />,
  fan: (
    <>
      <path d="M2.6 8h3.6" />
      <path d="M6.2 8c2.4 0 2.6-4.2 6.6-4.2" />
      <path d="M6.2 8h6.6" />
      <path d="M6.2 8c2.4 0 2.6 4.2 6.6 4.2" />
    </>
  ),
  heartbeat: <path d="M1.5 8.5h3l1.6-3.5 3 7 1.7-3.5h3.7" />,
  lost: (
    <>
      <path d="M1.5 8.5h2.3l1.5-3.7 2.6 7 1.2-3.3" />
      <path d="M11.9 8.5h.1M14.5 8.5h.1" />
    </>
  ),
  stopped: <rect x="4.2" y="4.2" width="7.6" height="7.6" rx="1.6" />,
  unregistered: (
    <>
      <path d="M5.7 5.9a2.3 2.3 0 1 1 3.3 2.1c-.7.4-1 .8-1 1.6" />
      <path d="M8 12.3v.1" />
    </>
  ),
  remote: (
    <>
      <path d="M2 5.2h10.2M9.6 2.6l2.6 2.6-2.6 2.6" />
      <path d="M14 10.8H3.8M6.4 8.2l-2.6 2.6 2.6 2.6" />
    </>
  ),
  bolt: <path d="M9.5 1 3 9h4.5L6 15l7-8.5H8.5z" />,
  retry: (
    <>
      <path d="M12.7 9.2A4.9 4.9 0 1 1 11.6 4.6" />
      <path d="M12.4 2.4v2.9H9.5" />
    </>
  ),
  sun: (
    <>
      <circle cx="8" cy="8" r="2.8" />
      <path d="M8 1.6v1.5M8 12.9v1.5M1.6 8h1.5M12.9 8h1.5M3.5 3.5l1 1M11.5 11.5l1 1M3.5 12.5l1-1M11.5 4.5l1-1" />
    </>
  ),
  moon: <path d="M13.2 9.6A5.6 5.6 0 0 1 6.4 2.8a5.6 5.6 0 1 0 6.8 6.8z" />,
  database: (
    <>
      <ellipse cx="8" cy="3.8" rx="5" ry="1.9" />
      <path d="M3 3.8v8.4c0 1 2.2 1.9 5 1.9s5-.9 5-1.9V3.8" />
      <path d="M3 8c0 1 2.2 1.9 5 1.9S13 9 13 8" />
    </>
  ),
  refresh: (
    <>
      <path d="M13.3 8A5.3 5.3 0 1 1 11.7 4.2" />
      <path d="M12.3 1.8v2.9H9.4" />
    </>
  ),
  copy: (
    <>
      <rect x="5.5" y="5.5" width="8" height="8" rx="1.6" />
      <path d="M10.5 5.5V3.6c0-.9-.7-1.6-1.6-1.6H3.6C2.7 2 2 2.7 2 3.6v5.3c0 .9.7 1.6 1.6 1.6h1.9" />
    </>
  ),
  clock: (
    <>
      <circle cx="8" cy="8" r="6" />
      <path d="M8 4.8V8l2.2 1.4" />
    </>
  ),
  hook: (
    <>
      <path d="M5 2.5v6a3 3 0 0 0 6 0V7" />
      <path d="M9 9l2-2 2 2" />
    </>
  ),
  play: <path d="M4.8 3.2v9.6L12.6 8z" />,
  stepBack: (
    <>
      <path d="M3.5 3v10" />
      <path d="M12.5 3.5 6 8l6.5 4.5z" />
    </>
  ),
  stepForward: (
    <>
      <path d="M12.5 3v10" />
      <path d="M3.5 3.5 10 8l-6.5 4.5z" />
    </>
  ),
  history: (
    <>
      <path d="M2.6 8A5.4 5.4 0 1 0 4.2 4.2" />
      <path d="M2.2 2.2v2.6h2.6" />
      <path d="M8 5v3.2l2 1.3" />
    </>
  ),
  pause: <path d="M5.5 3.5v9M10.5 3.5v9" />,
  warning: (
    <>
      <path d="M8 2.2l6 11H2z" />
      <path d="M8 6.5v3M8 11.6v.1" />
    </>
  ),
  lock: (
    <>
      <rect x="3.5" y="7" width="9" height="6.5" rx="1.5" />
      <path d="M5.5 7V5a2.5 2.5 0 0 1 5 0v2" />
    </>
  ),
  pencil: <path d="M10.5 2.5l3 3L6 13H3v-3z" />,
  info: (
    <>
      <circle cx="8" cy="8" r="6" />
      <path d="M8 7.2v4M8 4.8v.1" />
    </>
  ),
  waitClock: (
    <>
      <circle cx="8" cy="8" r="6" />
      <path d="M8 4.8V8l2.2 1.4" />
    </>
  ),
} as const;

export type IconName = keyof typeof ICON_PATHS;

export function Icon({ name, size = 16, strokeWidth = 1.7 }: { name: IconName; size?: number; strokeWidth?: number }) {
  return (
    <svg
      width={size}
      height={size}
      viewBox="0 0 16 16"
      fill="none"
      stroke="currentColor"
      strokeWidth={strokeWidth}
      strokeLinecap="round"
      strokeLinejoin="round"
      aria-hidden="true"
      style={{ flex: 'none' }}
    >
      {ICON_PATHS[name]}
    </svg>
  );
}
