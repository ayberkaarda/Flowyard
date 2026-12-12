import { JsonNumber, type JsonValue } from '../json/value.ts';
import { resolvePlain } from './profile.ts';

/** Characters a plain scalar may start with; anything else is quoted. */
const PLAIN_START = /^[\p{L}\p{N}_/(]/u;
/** Characters a plain scalar may hold. Flow indicators, quotes, `#`, `&`, `*`, `!`, `|`, `>`, `%`, `@` and backtick are left out. */
const PLAIN_BODY = /^[\p{L}\p{N}\p{M} _./()+=~^;<>:$-]*$/u;

/** Whether a string can be written as a plain scalar that the profile reads back as the same string. */
export function plainSafe(s: string): boolean {
  if (s === '' || s !== s.trim() || !PLAIN_START.test(s) || !PLAIN_BODY.test(s)) {
    return false;
  }
  if (s.includes(': ') || s.endsWith(':') || s.includes('  ')) {
    return false;
  }
  return resolvePlain(s).kind === 'string';
}

/**
 * A double-quoted scalar using only escapes that YAML 1.1 and 1.2 both define: `\"`, `\\`, `\n`, `\t`, `\r`, `\b`,
 * `\f` and `\uXXXX`; never `\/`.
 */
export function doubleQuoted(s: string): string {
  let out = '"';
  for (const ch of s) {
    const c = ch.codePointAt(0) ?? 0;
    switch (ch) {
      case '"':
        out += '\\"';
        break;
      case '\\':
        out += '\\\\';
        break;
      case '\n':
        out += '\\n';
        break;
      case '\t':
        out += '\\t';
        break;
      case '\r':
        out += '\\r';
        break;
      case '\b':
        out += '\\b';
        break;
      case '\f':
        out += '\\f';
        break;
      default:
        if (c < 0x20 || (c >= 0x7f && c <= 0x9f) || c === 0x2028 || c === 0x2029 || c === 0xfeff || c === 0xfffe
          || c === 0xffff) {
          out += `\\u${c.toString(16).toUpperCase().padStart(4, '0')}`;
        } else {
          out += ch;
        }
    }
  }
  return `${out}"`;
}

/**
 * A number literal in a form the profile accepts, with the same exact value: an exponent needs a fraction and a sign
 * (`1e5` is written `1.0e+5`, `1E-7` as `1.0E-7`), because YAML 1.1 reads the other forms as strings.
 */
export function profileNumber(literal: string): string {
  const m = /^(-?\d+)(\.\d+)?(?:([eE])([-+]?)(\d+))?$/.exec(literal);
  if (m === null || m[3] === undefined) {
    return literal;
  }
  return `${m[1] ?? ''}${m[2] ?? '.0'}${m[3]}${m[4] === '' ? '+' : m[4] ?? '+'}${m[5] ?? ''}`;
}

function scalar(value: JsonValue): string | undefined {
  if (value === null) {
    return 'null';
  }
  if (typeof value === 'boolean') {
    return value ? 'true' : 'false';
  }
  if (value instanceof JsonNumber) {
    return profileNumber(value.literal);
  }
  if (typeof value === 'string') {
    return plainSafe(value) ? value : doubleQuoted(value);
  }
  if (Array.isArray(value) && value.length === 0) {
    return '[]';
  }
  if (value instanceof Map && value.size === 0) {
    return '{}';
  }
  return undefined;
}

/** Lines of a non-empty collection, without indentation of their own. */
function block(value: JsonValue[] | Map<string, JsonValue>): string[] {
  const lines: string[] = [];
  if (Array.isArray(value)) {
    for (const item of value) {
      const inline = scalar(item);
      if (inline !== undefined) {
        lines.push(`- ${inline}`);
      } else {
        const child = block(item as JsonValue[] | Map<string, JsonValue>);
        child.forEach((line, i) => lines.push(i === 0 ? `- ${line}` : `  ${line}`));
      }
    }
    return lines;
  }
  for (const [k, v] of value) {
    const key = plainSafe(k) ? k : doubleQuoted(k);
    const inline = scalar(v);
    if (inline !== undefined) {
      lines.push(`${key}: ${inline}`);
    } else {
      lines.push(`${key}:`);
      block(v as JsonValue[] | Map<string, JsonValue>).forEach((line) => lines.push(`  ${line}`));
    }
  }
  return lines;
}

/**
 * YAML text of a JSON value in the Flowyard profile: block style, two-space indent, members in their order. Reading
 * it back with {@link compileYaml} gives an equal value. `header` lines are written first as comments.
 */
export function emitYaml(value: JsonValue, header: readonly string[] = []): string {
  const comments = header.map((line) => `# ${line}`);
  const inline = scalar(value);
  const body = inline !== undefined ? [inline] : block(value as JsonValue[] | Map<string, JsonValue>);
  return `${[...comments, ...body].join('\n')}\n`;
}
