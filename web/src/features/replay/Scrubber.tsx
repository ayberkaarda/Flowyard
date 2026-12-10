import { useRef, type PointerEvent } from 'react';
import { Icon } from '../../components/icons';
import { SPEEDS, type Speed } from './describe';
import type { Timeline } from './timeline';

/** Per-transaction ticks are drawn up to this many positions; beyond it only marked ones. */
const PLAIN_TICKS_MAX = 120;
/** At most this many markers (failed attempts, causes) are drawn. */
const MARKS_MAX = 400;

export interface ScrubberProps {
  position: number;
  last: number;
  timeline: Timeline;
  playing: boolean;
  speed: Speed;
  atLive: boolean;
  complete: boolean;
  /** The history ends at a cut: the track ends with "history truncated here". */
  truncated: boolean;
  /** Transactions sequenced but not complete for the client yet (the settling edge while live). */
  settling: boolean;
  valueText: string;
  onSeek: (p: number) => void;
  onStep: (delta: -1 | 1) => void;
  onToggle: () => void;
  onSpeed: (speed: Speed) => void;
  onGoLive: () => void;
}

const at = (p: number, last: number) => (last <= 1 ? 0 : (p - 1) / (last - 1));
const leftOf = (frac: number) => `calc(12px + (100% - 24px) * ${frac.toFixed(5)})`;

/** The transport and the track: one position per transaction, labelled as an order of changes. */
export function Scrubber(props: ScrubberProps) {
  const { position, last, timeline, playing, speed, atLive, complete, truncated, settling, valueText } = props;
  const track = useRef<HTMLDivElement>(null);
  const dragging = useRef(false);

  const seekAt = (clientX: number) => {
    const box = track.current?.getBoundingClientRect();
    if (!box || last < 1) return;
    const frac = Math.min(1, Math.max(0, (clientX - box.left - 12) / Math.max(1, box.width - 24)));
    props.onSeek(Math.round(frac * (last - 1)) + 1);
  };
  const onPointerDown = (e: PointerEvent<HTMLDivElement>) => {
    dragging.current = true;
    try {
      e.currentTarget.setPointerCapture(e.pointerId);
    } catch {
      // Not every environment supports capture; dragging then follows the pointer while over the track.
    }
    e.currentTarget.focus();
    seekAt(e.clientX);
  };
  const onPointerMove = (e: PointerEvent<HTMLDivElement>) => {
    if (dragging.current) seekAt(e.clientX);
  };
  const onPointerUp = () => {
    dragging.current = false;
  };

  const marks = timeline.txs.filter((t) => t.failed || t.caused).slice(-MARKS_MAX);
  const plain = last <= PLAIN_TICKS_MAX ? Array.from({ length: last }, (_, i) => i + 1) : [];
  const frac = at(position, last);

  return (
    <div className="rp-scrub" data-testid="replay-scrubber">
      <div className="rp-transport">
        <div className="rp-pos" aria-hidden="true">
          <b className="disp">{position}</b>
          <span>of {last} {last === 1 ? 'change' : 'changes'}</span>
        </div>
        {atLive && (
          <span className="live" data-testid="replay-at-live">
            <i aria-hidden="true" />
            At live
          </span>
        )}
        {!complete && !atLive && (
          <button type="button" className="btn rp-btn-sm primary" onClick={props.onGoLive}>
            Go live
          </button>
        )}
        <button type="button" className="btn btn--icon" aria-label="Previous change" disabled={position <= 1} onClick={() => { props.onStep(-1); }}>
          <Icon name="stepBack" />
        </button>
        <button type="button" className="rp-play" aria-label={playing ? 'Pause' : 'Play'} aria-pressed={playing} onClick={props.onToggle} disabled={last < 1}>
          <Icon name={playing ? 'pause' : 'play'} size={18} strokeWidth={playing ? 2.4 : 1.7} />
        </button>
        <button type="button" className="btn btn--icon" aria-label="Next change" disabled={position >= last} onClick={() => { props.onStep(1); }}>
          <Icon name="stepForward" />
        </button>
        <div className="seg" role="group" aria-label="Speed">
          {SPEEDS.map((s) => (
            <button key={s} type="button" aria-pressed={s === speed} onClick={() => { props.onSpeed(s); }}>
              {s}×
            </button>
          ))}
        </div>
      </div>
      <div
        ref={track}
        className="rp-track"
        role="slider"
        tabIndex={0}
        aria-label="Change"
        aria-valuemin={last >= 1 ? 1 : 0}
        aria-valuemax={last}
        aria-valuenow={position}
        aria-valuetext={valueText}
        data-testid="replay-slider"
        onPointerDown={onPointerDown}
        onPointerMove={onPointerMove}
        onPointerUp={onPointerUp}
        onPointerCancel={onPointerUp}
      >
        <span className="rp-rail" />
        <span className="rp-fill" style={{ width: `calc((100% - 24px) * ${frac.toFixed(5)})` }} />
        {settling && <span className="rp-settle" style={{ left: leftOf(1), width: 18 }} aria-hidden="true" />}
        {plain.map((p) => (
          <span key={p} className="rp-tick" style={{ left: leftOf(at(p, last)) }} aria-hidden="true" />
        ))}
        {marks.map((t) =>
          t.failed ? (
            <span key={`f${String(t.tx)}`} className="rp-mark rp-mark--fail" style={{ left: leftOf(at(t.tx, last)) }} title={`Change ${String(t.tx)}: failed attempt`} aria-hidden="true" />
          ) : (
            <span key={`c${String(t.tx)}`} className="rp-mark rp-mark--cause" style={{ left: leftOf(at(t.tx, last)) }} title={`Change ${String(t.tx)}: has a cause`} aria-hidden="true" />
          ),
        )}
        {truncated && <span className="rp-cut" style={{ left: leftOf(1) }} aria-hidden="true" />}
        {last >= 1 && <span className="rp-thumb" style={{ left: leftOf(frac) }} aria-hidden="true" />}
      </div>
      <div className="rp-trk-l">
        <span>
          <b>1</b> run created
        </span>
        <span>Changes in order, not a time axis</span>
        {truncated ? (
          <span className="rp-cut-label" data-testid="replay-truncated">
            History truncated here
          </span>
        ) : (
          <span>
            <b>{last}</b> {complete ? 'last change' : 'latest so far'}
          </span>
        )}
      </div>
      <div className="rp-keys" aria-hidden="true">
        <span>
          <i className="rp-key-fail" /> failed attempt
        </span>
        <span>
          <i className="rp-key-cause" /> change with a cause
        </span>
        <span>
          <kbd>←</kbd> <kbd>→</kbd> step
        </span>
        <span>
          <kbd>Home</kbd> <kbd>End</kbd>
        </span>
        <span>
          <kbd>Space</kbd> play
        </span>
        <span>
          <kbd>[</kbd> <kbd>]</kbd> this task's changes
        </span>
      </div>
    </div>
  );
}
