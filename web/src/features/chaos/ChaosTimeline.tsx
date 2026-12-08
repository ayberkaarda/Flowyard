import { useLayoutEffect, useRef, useState } from 'react';
import { Icon, StateGlyph, type IconName } from '../../components/icons';
import { clock } from '../../domain/format';
import type { DisplayState } from '../../domain/taskState';
import { formatSpan, layoutTimeline, type Stop, type Timeline } from './timeline';

const FINISH_STATE: Record<string, DisplayState> = { SUCCEEDED: 'succeeded', FAILED: 'dead', CANCELLED: 'cancelled' };

/** Colour and glyph of one stop: injections are ink, inferred moments are dashed, the rest wear task states. */
function StopDisc({ stop }: { stop: Stop }) {
  const icon = (name: IconName, size = 16) => <Icon name={name} size={size} strokeWidth={1.8} />;
  switch (stop.kind) {
    case 'kill':
    case 'stall':
      return (
        <span className="ct-disc ct-disc--inject" aria-hidden="true">
          {stop.kind === 'kill' ? (
            <svg width="16" height="16" viewBox="0 0 16 16" fill="currentColor" aria-hidden="true">
              <path d="M9.5 1 3 9h4.5L6 15l7-8.5H8.5z" />
            </svg>
          ) : (
            icon('database')
          )}
        </span>
      );
    case 'heartbeat':
      return (
        <span className="ct-disc ct-disc--quiet" aria-hidden="true">
          {icon('heartbeat')}
        </span>
      );
    case 'lease':
    case 'stall-end':
      return (
        <span className="ct-disc ct-disc--inferred" aria-hidden="true">
          {icon(stop.kind === 'lease' ? 'heartbeat' : 'database')}
        </span>
      );
    default: {
      const state: DisplayState =
        stop.kind === 'finish'
          ? (FINISH_STATE[stop.runState ?? ''] ?? 'succeeded')
          : stop.kind === 'claim'
            ? 'running'
            : stop.kind === 'dead'
              ? 'dead'
              : 'retry';
      return (
        <span className={`ct-disc dot s-${state}`} aria-hidden="true">
          <StateGlyph state={state} size={16} strokeWidth={2.2} />
        </span>
      );
    }
  }
}

/** Follows the container's width so the strip uses the card it sits in and scrolls only when it must. */
function useWidth<T extends HTMLElement>(fallback: number) {
  const ref = useRef<T>(null);
  const [width, setWidth] = useState(fallback);
  useLayoutEffect(() => {
    const el = ref.current;
    if (!el) return undefined;
    const measure = () => {
      setWidth(Math.max(720, Math.floor(el.clientWidth)));
    };
    measure();
    if (typeof ResizeObserver === 'undefined') return undefined;
    const observer = new ResizeObserver(measure);
    observer.observe(el);
    return () => {
      observer.disconnect();
    };
  }, []);
  return [ref, width] as const;
}

export function ChaosTimeline({ timeline, now }: { timeline: Timeline; now: number }) {
  const [ref, width] = useWidth<HTMLDivElement>(1240);
  const layout = layoutTimeline(timeline, width, now);

  return (
    <>
      <div ref={ref} className="ct-scroll">
        <div className="ct" style={{ width: layout.width }}>
          {layout.solid && (
            <div className="ct__solid" aria-hidden="true" style={{ left: layout.solid.from, width: Math.max(0, layout.solid.to - layout.solid.from) }} />
          )}
          {layout.dotted && (
            <div className="ct__dotted" aria-hidden="true" style={{ left: layout.dotted.from, width: layout.dotted.to - layout.dotted.from }} />
          )}
          <ol className="ct__stops" aria-label="Recovery timeline">
            {layout.stops.map(({ stop, x, side }) => (
              <li
                key={stop.id}
                className={`ct-stop ct-stop--${side}${stop.upcoming ? ' ct-stop--upcoming' : ''}`}
                style={{ left: x }}
                data-stop={stop.kind}
              >
                <StopDisc stop={stop} />
                <div className="ct-stop__label">
                  <b>{stop.title}</b>
                  <span>{stop.detail}</span>
                </div>
              </li>
            ))}
          </ol>
          {layout.now && (
            <div className={`ct__now ct__now--${layout.now.side}`} style={{ left: layout.now.x }} aria-hidden="true">
              <span>now {clock(now)}</span>
            </div>
          )}
          {layout.bracket && layout.bracket.to > layout.bracket.from && (
            <>
              <div
                className="ct__bracket"
                aria-hidden="true"
                style={{ left: layout.bracket.from, width: layout.bracket.to - layout.bracket.from }}
              />
              <div
                className="ct__bracket-label"
                data-testid="chaos-recovery"
                style={{ left: layout.bracket.from, width: Math.max(220, layout.bracket.to - layout.bracket.from) }}
              >
                {layout.bracket.label}
              </div>
            </>
          )}
        </div>
      </div>
      {timeline.note && <p className="ct-note">{timeline.note}</p>}
      <dl className="ct-stats">
        {timeline.stats.map((s) => (
          <div key={s.key} className="ct-stat" data-testid={`chaos-stat-${s.key}`}>
            <dt className="label">{s.label}</dt>
            <dd className={s.value === null ? 'ct-stat--pending' : 'disp'}>
              {s.value === null ? 'waiting' : s.count ? String(s.value) : formatSpan(s.value)}
            </dd>
          </div>
        ))}
      </dl>
    </>
  );
}
