import { CompileError, type Problem } from '../errors.ts';
import { beyondDouble } from './decimal.ts';
import { DEFAULT_LIMITS, type CompileLimits, decodeUtf8, utf8Length } from './limits.ts';
import { LineIndex, type Position, type SourceNode } from './source.ts';
import { JsonNumber, type JsonValue, hasLoneSurrogate, index, member } from './value.ts';

/** A parsed source: the value and where each part of it came from. */
export interface Parsed {
  readonly value: JsonValue;
  readonly source: SourceNode;
}

/**
 * Reads JSON exactly: numbers keep their literals, duplicate member names are refused (with the path of the second
 * one), strings with lone surrogates are refused, and the compiler's limits apply. Throws {@link CompileError}.
 */
export function readJson(input: string | Uint8Array, limits: CompileLimits = DEFAULT_LIMITS): Parsed {
  let text: string;
  if (typeof input === 'string') {
    text = input.startsWith('\uFEFF') ? input.slice(1) : input;
  } else {
    if (input.length > limits.maxBytes) {
      throw tooLarge(input.length, limits);
    }
    const decoded = decodeUtf8(input);
    if (decoded === null) {
      throw new CompileError([{ code: 'INVALID_ENCODING', path: '', message: 'the source is not UTF-8' }]);
    }
    text = decoded;
  }
  const size = utf8Length(text);
  if (size > limits.maxBytes) {
    throw tooLarge(size, limits);
  }
  return new Reader(text, limits).document();
}

function tooLarge(size: number, limits: CompileLimits): CompileError {
  return new CompileError([{ code: 'TOO_LARGE', path: '', message:
    `the source is ${String(size)} bytes; the limit is ${String(limits.maxBytes)}` }]);
}

class Reader {
  private i = 0;
  private readonly lines: LineIndex;
  private readonly text: string;
  private readonly limits: CompileLimits;

  constructor(text: string, limits: CompileLimits) {
    this.text = text;
    this.limits = limits;
    this.lines = new LineIndex(text);
  }

  private fail(code: string, message: string, path: string, at = this.i): never {
    const position: Position = this.lines.at(at);
    const problem: Problem = { code, path, message, line: position.line, column: position.column };
    throw new CompileError([problem]);
  }

  private ws(): void {
    while (this.i < this.text.length) {
      const c = this.text.charCodeAt(this.i);
      if (c === 0x20 || c === 0x09 || c === 0x0a || c === 0x0d) {
        this.i++;
      } else {
        break;
      }
    }
  }

  document(): Parsed {
    this.ws();
    const result = this.value('', 0);
    this.ws();
    if (this.i < this.text.length) {
      this.fail('JSON_SYNTAX', 'unexpected text after the value', '');
    }
    return result;
  }

  private value(path: string, depth: number): Parsed {
    const start = this.i;
    const position = this.lines.at(start);
    const c = this.text.charAt(this.i);
    if (c === '{' || c === '[') {
      if (depth >= this.limits.maxDepth) {
        this.fail('TOO_DEEP', `collections nest deeper than ${String(this.limits.maxDepth)} levels`, path);
      }
      return c === '{' ? this.object(path, depth + 1, position) : this.array(path, depth + 1, position);
    }
    if (c === '"') {
      return { value: this.string(path), source: { position } };
    }
    for (const [word, value] of [['true', true], ['false', false], ['null', null]] as const) {
      if (this.text.startsWith(word, this.i)) {
        this.i += word.length;
        return { value, source: { position } };
      }
    }
    const m = /-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][-+]?[0-9]+)?/y;
    m.lastIndex = this.i;
    const found = m.exec(this.text);
    if (found === null || found[0] === '' || found[0] === '-') {
      this.fail('JSON_SYNTAX', c === '' ? 'unexpected end of the source' : `unexpected character '${c}'`, path);
    }
    const literal = found[0];
    if (literal.length > this.limits.maxNumberLength) {
      this.fail('NUMBER_TOO_LONG', `the number has ${String(literal.length)} characters; the limit is `
        + String(this.limits.maxNumberLength), path);
    }
    if (beyondDouble(literal)) {
      this.fail('NUMBER_OUT_OF_RANGE', `${literal.slice(0, 40)} is beyond the range of a double; the API would `
        + 'store it as the string "Infinity"', path);
    }
    this.i += literal.length;
    return { value: new JsonNumber(literal), source: { position } };
  }

  private object(path: string, depth: number, position: Position): Parsed {
    this.i++;
    const value = new Map<string, JsonValue>();
    const members = new Map<string, SourceNode>();
    this.ws();
    if (this.text.charAt(this.i) === '}') {
      this.i++;
      return { value, source: { position, members } };
    }
    for (;;) {
      this.ws();
      if (this.text.charAt(this.i) !== '"') {
        this.fail('JSON_SYNTAX', 'expected a member name in double quotes', path);
      }
      const keyAt = this.i;
      const key = this.string(path);
      const childPath = member(path, key);
      if (value.has(key)) {
        this.fail('JSON_DUPLICATE_KEY', `the member '${key}' appears more than once`, childPath, keyAt);
      }
      this.ws();
      if (this.text.charAt(this.i) !== ':') {
        this.fail('JSON_SYNTAX', "expected ':' after the member name", childPath);
      }
      this.i++;
      this.ws();
      const child = this.value(childPath, depth);
      child.source.keyPosition = this.lines.at(keyAt);
      value.set(key, child.value);
      members.set(key, child.source);
      this.ws();
      const next = this.text.charAt(this.i);
      this.i++;
      if (next === '}') {
        return { value, source: { position, members } };
      }
      if (next !== ',') {
        this.fail('JSON_SYNTAX', "expected ',' or '}'", path, this.i - 1);
      }
    }
  }

  private array(path: string, depth: number, position: Position): Parsed {
    this.i++;
    const value: JsonValue[] = [];
    const items: SourceNode[] = [];
    this.ws();
    if (this.text.charAt(this.i) === ']') {
      this.i++;
      return { value, source: { position, items } };
    }
    for (;;) {
      this.ws();
      const child = this.value(index(path, value.length), depth);
      value.push(child.value);
      items.push(child.source);
      this.ws();
      const next = this.text.charAt(this.i);
      this.i++;
      if (next === ']') {
        return { value, source: { position, items } };
      }
      if (next !== ',') {
        this.fail('JSON_SYNTAX', "expected ',' or ']'", path, this.i - 1);
      }
    }
  }

  private string(path: string): string {
    const start = this.i;
    this.i++;
    let out = '';
    for (;;) {
      const c = this.text.charAt(this.i);
      if (c === '') {
        this.fail('JSON_SYNTAX', 'unterminated string', path, start);
      }
      if (c === '"') {
        this.i++;
        break;
      }
      if (c.charCodeAt(0) < 0x20) {
        this.fail('JSON_SYNTAX', 'control character in a string; escape it', path);
      }
      if (c === '\\') {
        const e = this.text.charAt(this.i + 1);
        const simple: Record<string, string> = { '"': '"', '\\': '\\', '/': '/', b: '\b', f: '\f', n: '\n', r: '\r',
          t: '\t' };
        if (e in simple) {
          out += simple[e] ?? '';
          this.i += 2;
        } else if (e === 'u' && /^[0-9a-fA-F]{4}$/.test(this.text.slice(this.i + 2, this.i + 6))) {
          out += String.fromCharCode(parseInt(this.text.slice(this.i + 2, this.i + 6), 16));
          this.i += 6;
        } else {
          this.fail('JSON_SYNTAX', 'invalid escape in a string', path);
        }
        continue;
      }
      out += c;
      this.i++;
    }
    if (hasLoneSurrogate(out)) {
      this.fail('INVALID_ENCODING', 'the string holds a lone surrogate, which cannot be encoded as UTF-8', path,
        start);
    }
    return out;
  }
}
