import type { ReactNode } from 'react';

const TOKEN = /("(?:\\.|[^"\\])*")(\s*:)?|(-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?)|(true|false|null)/g;

/** Splits one line of JSON into coloured spans: keys, strings, and plain punctuation. */
export function highlightJsonLine(line: string): ReactNode[] {
  const out: ReactNode[] = [];
  let last = 0;
  let i = 0;
  for (const match of line.matchAll(TOKEN)) {
    const start = match.index;
    if (start > last) out.push(line.slice(last, start));
    const [whole, str, colon, number, literal] = match;
    if (str !== undefined && colon !== undefined) {
      out.push(<span key={i++} className="k">{str}</span>, colon);
    } else if (str !== undefined) {
      out.push(<span key={i++} className="s">{str}</span>);
    } else if (number !== undefined || literal !== undefined) {
      out.push(<span key={i++} className="v">{whole}</span>);
    }
    last = start + whole.length;
  }
  if (last < line.length) out.push(line.slice(last));
  return out;
}

/** Compact JSON on one line with readable spacing: { "a": 1, "b": [1, 2] }. */
export function compactJson(value: unknown): string {
  if (Array.isArray(value)) return value.length ? `[${value.map(compactJson).join(', ')}]` : '[]';
  if (value !== null && typeof value === 'object') {
    const entries = Object.entries(value as Record<string, unknown>);
    return entries.length ? `{ ${entries.map(([k, v]) => `${JSON.stringify(k)}: ${compactJson(v)}`).join(', ')} }` : '{}';
  }
  const text = JSON.stringify(value) as string | undefined;
  return text ?? 'null';
}

const WRAP_AT = 78;

/**
 * One object as `{ "a": 1, "b": 2 }`, continued on indented lines once a line gets long, so a
 * task stays readable without horizontal scrolling.
 */
export function wrapObject(value: unknown, indent: number): string {
  if (value === null || typeof value !== 'object' || Array.isArray(value)) return compactJson(value);
  const parts = Object.entries(value as Record<string, unknown>).map(([k, v]) => `${JSON.stringify(k)}: ${compactJson(v)}`);
  if (parts.length === 0) return '{}';
  const lines: string[] = [];
  let line = '{ ';
  parts.forEach((part, i) => {
    const piece = part + (i < parts.length - 1 ? ',' : ' }');
    const fresh = line === '{ ' || line.trim() === '';
    if (!fresh && line.length + 1 + piece.length > WRAP_AT) {
      lines.push(line.trimEnd());
      line = `${' '.repeat(indent)}${piece}`;
    } else {
      line = fresh ? `${line}${piece}` : `${line} ${piece}`;
    }
  });
  lines.push(line);
  return lines.join('\n');
}

/**
 * Formats a workflow definition the way people read it: top-level fields on their own lines and
 * one task per line, so a task and its dependencies stay together.
 */
export function formatDefinition(definition: unknown): string {
  if (definition === null || typeof definition !== 'object' || Array.isArray(definition)) {
    return JSON.stringify(definition, null, 2);
  }
  const entries = Object.entries(definition as Record<string, unknown>);
  const body = entries.map(([key, value], index) => {
    const comma = index < entries.length - 1 ? ',' : '';
    if (key === 'tasks' && Array.isArray(value)) {
      const tasks = value.map((t, i) => `    ${wrapObject(t, 6)}${i < value.length - 1 ? ',' : ''}`);
      return `  "tasks": [\n${tasks.join('\n')}\n  ]${comma}`;
    }
    return `  ${JSON.stringify(key)}: ${compactJson(value)}${comma}`;
  });
  return `{\n${body.join('\n')}\n}`;
}
