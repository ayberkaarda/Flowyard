import { Icon, type IconName } from '../../components/icons';
import { StateDot } from '../../components/ui';
import { number, stageText, type SlotPill } from './stage';
import type { WorkersView } from './view';

function PillDot({ kind }: { kind: SlotPill['kind'] }) {
  if (kind === 'busy') return <StateDot state="running" />;
  if (kind === 'free') return <StateDot state="pending" />;
  const [state, icon]: [string, IconName] = kind === 'gone' ? ['s-retry', 'lost'] : ['s-pending', 'unregistered'];
  return (
    <span className={`dot ${state}`} style={{ width: 26, height: 26, borderWidth: 2 }} aria-hidden="true">
      <Icon name={icon} size={13} strokeWidth={2.2} />
    </span>
  );
}

/** Can anything run my tasks, and how full is it. `elapsed`: milliseconds since the read. */
export function SlotsStage({ view, elapsed, stale }: { view: WorkersView; elapsed: number; stale: boolean }) {
  const { headline, sentence, red, bar, pills } = stageText(view, elapsed, stale);
  return (
    <section className={`stage${stale ? ' stage--stale' : ''}`} aria-label="Slots" data-testid="worker-slots">
      <div className="stage__head">
        <h2 className={`disp${red ? ' wk-none' : ''}`} data-testid="slots-headline">
          {headline}
        </h2>
        <p>{sentence}</p>
      </div>
      {(bar !== null || pills.length > 0) && (
        <div className="wk-use">
          {bar && (
            <div className="wk-cap" role="img" aria-label={bar.label}>
              {bar.parts.map((part) => (
                <i key={part.kind} className={part.kind} style={{ flexGrow: part.size }} />
              ))}
            </div>
          )}
          {pills.length > 0 && (
            <ul className="legend" aria-label="Slots by use">
              {pills.map((pill) => (
                <li key={pill.label} className="lg">
                  <PillDot kind={pill.kind} />
                  {pill.label} <b>{number(pill.count)}</b>
                </li>
              ))}
            </ul>
          )}
        </div>
      )}
    </section>
  );
}
