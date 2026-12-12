import { Fragment, type ReactNode } from 'react';
import { highlightJsonLine } from './json';

export function CodeView({
  text,
  badLines,
  label,
  highlight = highlightJsonLine,
}: {
  text: string;
  badLines?: ReadonlySet<number>;
  label?: string;
  /** Colours one line; JSON by default. */
  highlight?: (line: string) => ReactNode[];
}) {
  // A final line break ends the last line; it does not start an empty one.
  const lines = (text.endsWith('\n') ? text.slice(0, -1) : text).split('\n');
  return (
    <div className="code" role="region" aria-label={label} tabIndex={0}>
      {lines.map((line, index) => {
        const n = index + 1;
        return (
          <Fragment key={n}>
            <span className="n" aria-hidden="true">{n}</span>
            <span className={badLines?.has(n) ? 'l bad' : 'l'}>{highlight(line)}</span>
          </Fragment>
        );
      })}
    </div>
  );
}
