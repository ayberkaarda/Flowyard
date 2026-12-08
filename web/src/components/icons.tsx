import type { SVGProps } from 'react';

type IconProps = SVGProps<SVGSVGElement>;

function base(props: IconProps) {
  return {
    width: 16,
    height: 16,
    viewBox: '0 0 16 16',
    fill: 'none',
    stroke: 'currentColor',
    strokeWidth: 1.5,
    strokeLinecap: 'round' as const,
    strokeLinejoin: 'round' as const,
    'aria-hidden': true,
    focusable: false,
    ...props,
  };
}

/** Brand mark: three yard tracks merging into one, read as a tiny DAG. */
export function BrandMark(props: IconProps) {
  return (
    <svg {...base(props)} viewBox="0 0 20 20" width={20} height={20}>
      <circle cx="4" cy="4.5" r="2" />
      <circle cx="4" cy="15.5" r="2" />
      <circle cx="16" cy="10" r="2.25" fill="currentColor" stroke="none" />
      <path d="M6 4.5h2.5c2 0 3 1 3.6 2.6l.5 1.2c.3.9 1 1.7 1.9 1.7M6 15.5h2.5c2 0 3-1 3.6-2.6l.5-1.2c.3-.9 1-1.7 1.9-1.7" />
    </svg>
  );
}

export function RunsIcon(props: IconProps) {
  return (
    <svg {...base(props)}>
      <path d="M2.5 4h2M2.5 8h2M2.5 12h2M7 4h6.5M7 8h6.5M7 12h4" />
    </svg>
  );
}

export function WorkflowsIcon(props: IconProps) {
  return (
    <svg {...base(props)}>
      <rect x="1.75" y="2.25" width="4.5" height="3.5" rx="1" />
      <rect x="1.75" y="10.25" width="4.5" height="3.5" rx="1" />
      <rect x="9.75" y="6.25" width="4.5" height="3.5" rx="1" />
      <path d="M6.25 4h1.5a1 1 0 0 1 1 1v6a1 1 0 0 1-1 1h-1.5M8.75 8h1" />
    </svg>
  );
}

export function DeadLetterIcon(props: IconProps) {
  return (
    <svg {...base(props)}>
      <path d="M2 9.5l1.6-5.2A1.5 1.5 0 0 1 5 3.25h6a1.5 1.5 0 0 1 1.4 1.05L14 9.5V12a1.25 1.25 0 0 1-1.25 1.25h-9.5A1.25 1.25 0 0 1 2 12z" />
      <path d="M2 9.5h3.25l.75 1.5h4l.75-1.5H14" />
    </svg>
  );
}

export function TerminalIcon(props: IconProps) {
  return (
    <svg {...base(props)}>
      <path d="M3 4.5l3 3-3 3M8 11.5h5" />
    </svg>
  );
}
