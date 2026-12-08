import { Fragment } from 'react';
import { highlightJsonLine } from './json';

export function CodeView({ text, badLines, label }: { text: string; badLines?: ReadonlySet<number>; label?: string }) {
  const lines = text.split('\n');
  return (
    <div className="code" role="region" aria-label={label} tabIndex={0}>
      {lines.map((line, index) => {
        const n = index + 1;
        return (
          <Fragment key={n}>
            <span className="n" aria-hidden="true">{n}</span>
            <span className={badLines?.has(n) ? 'l bad' : 'l'}>{highlightJsonLine(line)}</span>
          </Fragment>
        );
      })}
    </div>
  );
}
