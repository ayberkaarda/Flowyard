import type { ReactNode } from 'react';
import { highlightJsonLine } from '../../components/json';
import type { DefinitionFormat } from './format';

const NUMBER = /^-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][-+]?[0-9]+)?$/;
const DOUBLE_QUOTED = /^"(?:\\.|[^"\\])*"/;

function scalar(text: string, key: number): ReactNode {
  if (text === '') return null;
  if (text === '[]' || text === '{}') return <span key={key} className="p">{text}</span>;
  if (NUMBER.test(text) || text === 'true' || text === 'false' || text === 'null') return <span key={key} className="v">{text}</span>;
  return <span key={key} className="s">{text}</span>;
}

/**
 * Splits one line of block YAML (as the SDK's emitter writes it) into coloured spans: keys, strings, numbers and
 * the quiet punctuation (`- `, `:`, `[]`) and comments.
 */
export function highlightYamlLine(line: string): ReactNode[] {
  const out: ReactNode[] = [];
  let k = 0;
  let rest = line;
  const indent = /^ */.exec(rest)?.[0] ?? '';
  if (indent) out.push(indent);
  rest = rest.slice(indent.length);
  if (rest.startsWith('#')) return [...out, <span key={k} className="c">{rest}</span>];
  const dash = /^(?:- )+/.exec(rest)?.[0];
  if (dash) {
    out.push(<span key={k++} className="p">{dash}</span>);
    rest = rest.slice(dash.length);
  }
  // A key: double-quoted, or plain up to the first ": " (or a final ":").
  const quoted = DOUBLE_QUOTED.exec(rest)?.[0];
  let keyEnd = -1;
  const after = quoted ? rest.slice(quoted.length) : '';
  if (quoted && (after === ':' || after.startsWith(': '))) {
    keyEnd = quoted.length;
  } else if (!rest.startsWith('"')) {
    const colon = rest.indexOf(': ');
    keyEnd = colon >= 0 ? colon : rest.endsWith(':') ? rest.length - 1 : -1;
  }
  if (keyEnd >= 0) {
    out.push(<span key={k++} className="k">{rest.slice(0, keyEnd)}</span>, <span key={k++} className="p">:</span>);
    rest = rest.slice(keyEnd + 1);
    const space = /^ */.exec(rest)?.[0] ?? '';
    if (space) out.push(space);
    rest = rest.slice(space.length);
  }
  out.push(scalar(rest, k));
  return out;
}

export function highlightLine(line: string, format: DefinitionFormat): ReactNode[] {
  return format === 'yaml' ? highlightYamlLine(line) : highlightJsonLine(line);
}
