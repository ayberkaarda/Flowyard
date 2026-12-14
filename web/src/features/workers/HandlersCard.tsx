import { memo, useState, type ReactNode } from 'react';
import { Icon, StateGlyph } from '../../components/icons';
import { SrOnly } from '../../components/ui';
import { plural } from '../../domain/format';
import { number } from './stage';
import { MAX_NAMED, type HandlerCoverage, type Handlers } from './view';
import './workers.css';

/** More rows without a gap than this are folded. */
const MAX_QUIET_ROWS = 12;
/** More rows of one kind than this are never drawn: names come from the workers, and there can be thousands. */
const MAX_ROWS = 50;

function lead({ live, items, gaps, lacking, cut }: Handlers, truncated: boolean): string {
  const total = items.length;
  if (live === 0) return 'No live worker to check these on.';
  if (gaps > 0) {
    return `${number(gaps)} of ${number(total)} ${gaps === 1 ? 'is' : 'are'} missing on ${truncated ? 'at least ' : ''}${plural(lacking, 'worker')}.`;
  }
  if (cut > 0) return 'No gap among the names the API lists.';
  const all = total === 1 ? 'it' : `all ${number(total)}`;
  if (truncated) return `Every listed live worker has ${all}.`;
  return live === 1 ? `Your worker has ${all}.` : `Every live worker has ${all}.`;
}

function Glyph({ status }: { status: HandlerCoverage['status'] }) {
  if (status === 'idle' || status === 'unsure') return <StateGlyph state="pending" size={16} />;
  return <Icon name={status === 'all' ? 'check' : status === 'some' ? 'warning' : 'close'} size={16} strokeWidth={1.8} />;
}

const ROW_CLASS: Record<HandlerCoverage['status'], string | undefined> = { none: 'none', some: 'gap', unsure: 'off', all: undefined, idle: 'off' };

function Why({ handler, truncated, onShow }: { handler: HandlerCoverage; truncated: boolean; onShow: (name: string) => void }) {
  const { status, missing, missingOn } = handler;
  const unchecked = `Not checked on ${plural(handler.unsure, 'worker')} with more handlers than the API lists.`;
  if (status === 'unsure') return <span className="why">{unchecked}</span>;
  if (status === 'none') {
    if (handler.unsure > 0) return <span className="why">No live worker lists it. {unchecked}</span>;
    return <span className="why">{truncated ? 'No listed live worker has it.' : 'No live worker has it, so every attempt on them fails.'}</span>;
  }
  if (status !== 'some') return null;
  if (missing > MAX_NAMED) {
    return (
      <span className="why">
        Attempts that land on the other {number(missing)} fail.{' '}
        <button
          type="button"
          className="linkbtn"
          aria-label={`Show the ${number(missing)} without ${handler.name}`}
          onClick={() => {
            onShow(handler.name);
          }}
        >
          Show the {number(missing)}
        </button>
      </span>
    );
  }
  const [first = '', second = first] = missingOn;
  return (
    <span className="why">
      Attempts that land on <span className="mono">{first}</span>
      {second !== first && (
        <>
          {' '}
          or <span className="mono">{second}</span>
        </>
      )}{' '}
      fail.
    </span>
  );
}

function More({ children }: { children: ReactNode }) {
  return <div className="wk-more">{children}</div>;
}

export interface HandlersCardProps {
  handlers: Handlers;
  truncated: boolean;
  /** Filters the list to the live workers without a handler. */
  onShow: (name: string) => void;
}

/** Which handlers every live worker has. Drawn once per read, not with every tick of the ages. */
export const HandlersCard = memo(function HandlersCard({ handlers, truncated, onShow }: HandlersCardProps) {
  const [open, setOpen] = useState(false);
  const { live, items, gaps, cut } = handlers;
  const gapRows = items.slice(0, Math.min(gaps, MAX_ROWS));
  const quiet = items.length - gaps;
  const folded = !open && quiet > MAX_QUIET_ROWS;
  const quietRows = items.slice(gaps, gaps + (folded ? MAX_QUIET_ROWS : MAX_ROWS));
  const row = (h: HandlerCoverage) => (
    <li key={h.name} className={ROW_CLASS[h.status]} data-handler={h.name}>
      <Glyph status={h.status} />
      <span className="mono">{h.name}</span>
      {h.status !== 'idle' && (
        <span className="n">
          <SrOnly>on </SrOnly>
          {number(h.have)}/{number(live)}
          <SrOnly> live workers</SrOnly>
        </span>
      )}
      <Why handler={h} truncated={truncated} onShow={onShow} />
    </li>
  );
  return (
    <section className="card wk-side" id="handlers" tabIndex={-1} aria-labelledby="wk-handlers-title" data-testid="worker-handlers">
      <div className="wk-hd">
        <h2 id="wk-handlers-title" className="disp">
          Handlers
        </h2>
        <p>{lead(handlers, truncated)}</p>
      </div>
      {gapRows.length > 0 && (
        <ul className="wk-hl" aria-label={quietRows.length > 0 ? 'Handlers with a gap' : 'Handlers'}>
          {gapRows.map(row)}
        </ul>
      )}
      {gaps > gapRows.length && <More>+{number(gaps - gapRows.length)} more with a gap. The list says what each worker lacks.</More>}
      {quietRows.length > 0 && (
        <ul className="wk-hl" aria-label="Handlers">
          {quietRows.map(row)}
        </ul>
      )}
      {folded && (
        <More>
          <button
            type="button"
            className="linkbtn"
            onClick={() => {
              setOpen(true);
            }}
          >
            Show {quiet > MAX_ROWS ? `the first ${number(MAX_ROWS)}` : `all ${number(items.length)}`}
          </button>
        </More>
      )}
      {!folded && quiet > quietRows.length && <More>+{number(quiet - quietRows.length)} more without a known gap.</More>}
      {cut > 0 && <More>+{number(cut)} more, which the API does not list.</More>}
      {live > 0 && (
        <p className="wk-ft">A claim does not look at the handler. A worker without it fails the attempt, so every worker needs every handler.</p>
      )}
    </section>
  );
});
