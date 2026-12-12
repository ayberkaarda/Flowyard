import { JsonNumber, type JsonValue } from './value.ts';

/** A JSON string literal, escaped as `JSON.stringify` escapes it. */
export function quote(s: string): string {
  return JSON.stringify(s);
}

/**
 * JSON text of a value: numbers written with their literals, members in their order. `indent` 0 is compact; any
 * other value puts one member or element per line.
 */
export function writeJson(value: JsonValue, indent = 2): string {
  return write(value, indent, '') + (indent > 0 ? '\n' : '');
}

function write(value: JsonValue, indent: number, prefix: string): string {
  if (value === null) {
    return 'null';
  }
  if (typeof value === 'boolean') {
    return value ? 'true' : 'false';
  }
  if (typeof value === 'string') {
    return quote(value);
  }
  if (value instanceof JsonNumber) {
    return value.literal;
  }
  const inner = prefix + ' '.repeat(indent);
  const nl = indent > 0 ? '\n' : '';
  const sep = indent > 0 ? ': ' : ':';
  if (Array.isArray(value)) {
    if (value.length === 0) {
      return '[]';
    }
    return `[${nl}${value.map((v) => inner + write(v, indent, inner)).join(`,${nl}`)}${nl}${prefix}]`;
  }
  if (value.size === 0) {
    return '{}';
  }
  const members = [...value].map(([k, v]) => `${inner}${quote(k)}${sep}${write(v, indent, inner)}`);
  return `{${nl}${members.join(`,${nl}`)}${nl}${prefix}}`;
}
