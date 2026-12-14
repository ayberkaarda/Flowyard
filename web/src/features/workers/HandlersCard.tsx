import { useState } from 'react';
import { Icon, StateGlyph } from '../../components/icons';
import { SrOnly } from '../../components/ui';
import { plural } from '../../domain/format';
import { number } from './stage';
import type { HandlerCoverage, Handlers } from './view';
import './workers.css';

/** More rows without a gap than this are folded; a row with a gap never is. */
const MAX_QUIET_ROWS = 12;

function lead({ live, items, gaps, lacking, cut }: Handlers): string {
  const total = items.length;
  if (live === 0) return 'No live worker, so none of these can run.';
  if (gaps > 0) return `${number(gaps)} of ${number(total)} ${gaps === 1 ? 'is' : 'are'} missing on ${plural(lacking, 'worker')}.`;
  if (cut > 0) return 'No gap among the names the API lists.';
  const all = total === 1 ? 'it' : `all ${number(total)}`;
  return live === 1 ? `Your worker has ${all}.` : `Every live worker has ${all}.`;
}

function Glyph({ status }: { status: HandlerCoverage['status'] }) {
  if (status === 'idle' || status === 'unsure') return <StateGlyph state="pending" size={16} />;
  return <Icon name={status === 'all' ? 'check' : status === 'some' ? 'warning' : 'close'} size={16} strokeWidth={1.8} />;
}

const ROW_CLASS: Record<HandlerCoverage['status'], string | undefined> = { none: 'none', some: 'gap', unsure: 'off', all: undefined, idle: 'off' };

function Why({ handler, onShow }: { handler: HandlerCoverage; onShow: (name: string) => void }) {
  const unchecked = `Not checked on ${plural(handler.unsure, 'worker')} with more handlers than the API lists.`;
  if (handler.status === 'unsure') return <span className="why">{unchecked}</span>;
  if (handler.status === 'none') {
    return <span className="why">{handler.unsure > 0 ? `No live worker lists it. ${unchecked}` : 'No live worker has it. Every attempt fails.'}</span>;
  }
  if (handler.status !== 'some') return null;
  const n = handler.missingOn.length;
  if (n > 2) {
    return (
      <span className="why">
        Attempts that land on the other {number(n)} fail.{' '}
        <button
          type="button"
          className="linkbtn"
          aria-label={`Show the ${number(n)} without ${handler.name}`}
          onClick={() => {
            onShow(handler.name);
          }}
        >
          Show the {number(n)}
        </button>
      </span>
    );
  }
  const [first = '', second = first] = handler.missingOn;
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

/** Which handlers every live worker has. `onShow` filters the list to the live workers without one. */
export function HandlersCard({ handlers, onShow }: { handlers: Handlers; onShow: (name: string) => void }) {
  const [open, setOpen] = useState(false);
  const { live, items, gaps, cut } = handlers;
  const quiet = items.length - gaps;
  const folded = !open && quiet > MAX_QUIET_ROWS;
  const shown = folded ? items.slice(0, gaps + MAX_QUIET_ROWS) : items;
  return (
    <section className="card wk-side" id="handlers" tabIndex={-1} aria-labelledby="wk-handlers-title" data-testid="worker-handlers">
      <div className="wk-hd">
        <h2 id="wk-handlers-title" className="disp">
          Handlers
        </h2>
        <p>{lead(handlers)}</p>
      </div>
      <ul className="wk-hl" aria-label="Handlers">
        {shown.map((h) => (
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
            <Why handler={h} onShow={onShow} />
          </li>
        ))}
      </ul>
      {(folded || cut > 0) && (
        <div className="wk-more">
          {folded && (
            <button
              type="button"
              className="linkbtn"
              onClick={() => {
                setOpen(true);
              }}
            >
              Show all {number(items.length)}
            </button>
          )}
          {cut > 0 && <span>+{number(cut)} more, which the API does not list.</span>}
        </div>
      )}
      {live > 0 && (
        <p className="wk-ft">A claim does not look at the handler. A worker without it fails the attempt, so every worker needs every handler.</p>
      )}
    </section>
  );
}
