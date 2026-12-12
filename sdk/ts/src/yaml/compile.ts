import {
  type Document,
  CST,
  Lexer,
  type Node,
  isAlias,
  isMap,
  isPair,
  isScalar,
  isSeq,
  parseAllDocuments,
} from 'yaml';
import { CompileError, type Problem } from '../errors.ts';
import { beyondDouble } from '../json/decimal.ts';
import { DEFAULT_LIMITS, type CompileLimits, decodeUtf8, utf8Length } from '../json/limits.ts';
import type { Parsed } from '../json/read.ts';
import { LineIndex, type Position, type SourceNode } from '../json/source.ts';
import { JsonNumber, type JsonValue, hasLoneSurrogate, index, member } from '../json/value.ts';
import { refusal, resolvePlain } from './profile.ts';

/**
 * Compiles a YAML source to its JSON value under the Flowyard YAML profile (ADR 0011): the result is exactly the
 * source's value, or a {@link CompileError} listing every problem with its position. Nothing is ever expanded,
 * coerced or defaulted.
 */
export function compileYaml(input: string | Uint8Array, limits: CompileLimits = DEFAULT_LIMITS): Parsed {
  let text: string;
  if (typeof input === 'string') {
    text = input.startsWith('\uFEFF') ? input.slice(1) : input;
  } else {
    if (input.length > limits.maxBytes) {
      throw tooLarge(input.length, limits);
    }
    const decoded = decodeUtf8(input);
    if (decoded === null) {
      throw new CompileError([{ code: 'INVALID_ENCODING', path: '', message:
        'the source is not UTF-8 (UTF-16 and UTF-32 are not accepted)' }]);
    }
    text = decoded;
  }
  const size = utf8Length(text);
  if (size > limits.maxBytes) {
    throw tooLarge(size, limits);
  }
  return new Compiler(text, limits).compile();
}

function tooLarge(size: number, limits: CompileLimits): CompileError {
  return new CompileError([{ code: 'TOO_LARGE', path: '', message:
    `the source is ${String(size)} bytes; the limit is ${String(limits.maxBytes)}` }]);
}

/** Line breaks in YAML 1.1 but ordinary characters in YAML 1.2. */
const UNICODE_BREAKS = /[\u0085\u2028\u2029]/;

class Compiler {
  private readonly problems: Problem[] = [];
  /** `%` directive lines found by the lexer pass, with their offsets. */
  private readonly directives: { source: string; offset: number }[] = [];
  private readonly lines: LineIndex;

  private readonly text: string;
  private readonly limits: CompileLimits;

  constructor(text: string, limits: CompileLimits) {
    this.text = text;
    this.limits = limits;
    this.lines = new LineIndex(text);
  }

  private position(offset: number): Position {
    return this.lines.at(offset);
  }

  private problem(code: string, path: string, message: string, offset: number | undefined): void {
    const at = offset === undefined ? undefined : this.position(offset);
    this.problems.push(at === undefined ? { code, path, message }
      : { code, path, message, line: at.line, column: at.column });
  }

  private fail(): never {
    throw new CompileError(this.problems);
  }

  /**
   * Nesting found from the lexer's tokens before parsing, so deep input never reaches the parser (which is slow and
   * recursive on it): flow collections (`[`, `{`) open across the document, and block sequence or explicit key
   * indicators (`- - -`, `? ? ?`) on one line. The lexer is linear and not recursive, and it knows quoted and plain
   * scalars, so no quote character in the text can hide a bracket from it. Returns the offset where the limit is
   * passed, or -1. The same pass collects `%` directive lines, so the source is lexed once before parsing.
   */
  private nestingExceeded(): number {
    let depth = 0;
    let onLine = 0;
    let offset = 0;
    for (const token of new Lexer().lex(this.text)) {
      // The lexer also yields single control characters that mark structure without consuming source.
      const control = token.length === 1 && token.charCodeAt(0) < 0x20 && token !== '\n' && token !== '\t'
        && token !== '\r';
      if (CST.tokenType(token) === 'directive-line') {
        this.directives.push({ source: token, offset });
      }
      if (token === '[' || token === '{') {
        depth++;
      } else if ((token === ']' || token === '}') && depth > 0) {
        depth--;
      } else if (token === '-' || token === '?') {
        onLine++;
      } else if (token.includes('\n')) {
        onLine = 0;
      }
      if (depth > this.limits.maxDepth || onLine > this.limits.maxDepth) {
        return offset;
      }
      if (!control) {
        offset += token.length;
      }
    }
    return -1;
  }

  compile(): Parsed {
    const deep = this.nestingExceeded();
    if (deep >= 0) {
      this.problem('TOO_DEEP', '', `collections nest deeper than ${String(this.limits.maxDepth)} levels`, deep);
      this.fail();
    }
    const breakAt = this.text.search(UNICODE_BREAKS);
    let docs: Document.Parsed[];
    try {
      docs = parseAllDocuments(this.text, { version: '1.2', schema: 'failsafe', uniqueKeys: false, strict: true,
        prettyErrors: false }) as Document.Parsed[];
    } catch (e) {
      if (e instanceof RangeError) {
        this.problem('TOO_DEEP', '', `collections nest too deeply to parse (the limit is ${String(this.limits.maxDepth)})`,
          undefined);
        this.fail();
      }
      throw e;
    }
    if (breakAt >= 0) {
      this.problem('YAML_LINE_BREAK', '', `U+${this.text.charCodeAt(breakAt).toString(16).toUpperCase().padStart(4, '0')}`
        + ' is a line break in YAML 1.1 and an ordinary character in YAML 1.2; write it as an escape inside a '
        + 'double-quoted string', breakAt);
    }
    for (const directive of this.directives) {
      this.problem('YAML_DIRECTIVE', '', `the directive ${directive.source.trim()} is not allowed; a %YAML directive `
        + 'changes how scalars resolve', directive.offset);
    }
    if (docs.length > 1) {
      this.problem('YAML_MULTIPLE_DOCUMENTS', '', 'the source holds more than one document; one file holds one '
        + 'definition', docs[1]?.range[0]);
    }
    const doc = docs[0];
    // The first syntax error only: the ones after it are usually its consequences.
    const syntax = doc?.errors[0];
    if (syntax !== undefined) {
      this.problem('YAML_SYNTAX', '', this.syntaxMessage(syntax.message), syntax.pos[0]);
    }
    if (this.problems.length > 0) {
      this.fail();
    }
    if (doc === undefined || doc.contents === null || !isMap(doc.contents)) {
      this.problem('YAML_ROOT', '', 'a definition is a mapping at the root of the document', doc?.contents?.range[0]
        ?? 0);
      this.fail();
    }
    const result = this.node(doc.contents, '', 0);
    if (this.problems.length > 0 || result === undefined) {
      this.fail();
    }
    return result;
  }

  private syntaxMessage(message: string): string {
    const first = message.split('\n')[0] ?? message;
    if (/flow|Implicit keys|Nested mappings/i.test(first)) {
      return `${first} (a plain scalar starting with { or [ is a flow collection; quote a template such as `
        + '"{runId}:{taskKey}")';
    }
    return first;
  }

  /** The value of a node, or undefined after recording a problem. Depth counts collections. */
  private node(node: unknown, path: string, depth: number): Parsed | undefined {
    if (isAlias(node)) {
      this.problem('YAML_ALIAS', path, 'aliases are not allowed; nothing is expanded (re-use belongs in the '
        + 'TypeScript builder)', node.range?.[0]);
      return undefined;
    }
    const n = node as Node;
    if (n.anchor !== undefined) {
      this.problem('YAML_ALIAS', path, `the anchor &${n.anchor} is not allowed; anchors and aliases are refused`,
        n.range?.[0]);
      return undefined;
    }
    if (n.tag !== undefined) {
      this.problem('YAML_TAG', path, `the tag ${n.tag} is not allowed; tags change types and readers disagree on them`,
        n.range?.[0]);
      return undefined;
    }
    const position = this.position(n.range?.[0] ?? 0);
    if (isMap(n) || isSeq(n)) {
      if (depth >= this.limits.maxDepth) {
        this.problem('TOO_DEEP', path, `collections nest deeper than ${String(this.limits.maxDepth)} levels`,
          n.range?.[0]);
        return undefined;
      }
    }
    if (isMap(n)) {
      const value = new Map<string, JsonValue>();
      const members = new Map<string, SourceNode>();
      for (const pair of n.items) {
        if (!isPair(pair)) {
          continue;
        }
        const key = this.key(pair.key, path);
        if (key === undefined) {
          continue;
        }
        const childPath = member(path, key.name);
        if (value.has(key.name)) {
          this.problem('YAML_DUPLICATE_KEY', childPath, `the key '${key.name}' appears more than once in this mapping`,
            key.offset);
          continue;
        }
        if (pair.value === null) {
          this.problem('YAML_EMPTY_VALUE', childPath, 'the value is empty, which YAML reads as null; write null or ""',
            key.offset);
          continue;
        }
        const child = this.node(pair.value, childPath, depth + 1);
        if (child !== undefined) {
          child.source.keyPosition = this.position(key.offset);
          value.set(key.name, child.value);
          members.set(key.name, child.source);
        }
      }
      return { value, source: { position, members } };
    }
    if (isSeq(n)) {
      const value: JsonValue[] = [];
      const items: SourceNode[] = [];
      n.items.forEach((item, i) => {
        const child = item === null ? undefined : this.node(item, index(path, i), depth + 1);
        if (item === null) {
          this.problem('YAML_EMPTY_VALUE', index(path, i), 'the item is empty, which YAML reads as null; write null',
            n.range?.[0]);
        }
        value.push(child?.value ?? null);
        items.push(child?.source ?? { position });
      });
      return { value, source: { position, items } };
    }
    if (isScalar(n)) {
      const scalar = this.scalar(n, path);
      return scalar === undefined ? undefined : { value: scalar, source: { position } };
    }
    this.problem('YAML_SYNTAX', path, 'unexpected node', n.range?.[0]);
    return undefined;
  }

  private key(node: unknown, path: string): { name: string; offset: number } | undefined {
    if (node === null || !isScalar(node)) {
      const offset = (node as Node | null)?.range?.[0];
      this.problem('YAML_NON_STRING_KEY', path, 'a key must be a string; complex and empty keys are not allowed',
        offset);
      return undefined;
    }
    const offset = node.range?.[0] ?? 0;
    if (node.anchor !== undefined || node.tag !== undefined) {
      this.problem(node.anchor !== undefined ? 'YAML_ALIAS' : 'YAML_TAG', path, 'anchors and tags are not allowed on '
        + 'keys', offset);
      return undefined;
    }
    const text = String(node.value);
    if (node.type === 'PLAIN') {
      const r = resolvePlain(text);
      if (r.kind === 'refused') {
        this.problem('YAML_AMBIGUOUS_SCALAR', member(path, text), refusal(text, r.reading), offset);
        return undefined;
      }
      if (r.kind !== 'string') {
        this.problem('YAML_NON_STRING_KEY', member(path, text), `the key ${text} is not a string in YAML; quote it as `
          + `"${text}"`, offset);
        return undefined;
      }
    } else if (node.type === 'QUOTE_DOUBLE' && !this.escapesOk(node, path)) {
      return undefined;
    }
    if (hasLoneSurrogate(text)) {
      this.problem('INVALID_ENCODING', path, 'the key holds a lone surrogate, which cannot be encoded as UTF-8', offset);
      return undefined;
    }
    return { name: text, offset };
  }

  /** Refuses `\/` and backslash-tab escapes, which YAML 1.1 does not list or readers disagree on. */
  private escapesOk(node: Node, path: string): boolean {
    const range = node.range;
    if (range === undefined || range === null) {
      return true;
    }
    const raw = this.text.slice(range[0], range[1]);
    for (let i = 0; i < raw.length; i++) {
      if (raw.charAt(i) === '\\') {
        const next = raw.charAt(i + 1);
        if (next === '/' || next === '\t') {
          this.problem('YAML_ESCAPE', path, `the escape ${next === '/' ? '\\/' : 'backslash-tab'} is not in YAML 1.1 `
            + `or not portable; write ${next === '/' ? '/' : '\\t'}`, range[0] + i);
          return false;
        }
        i++;
      }
    }
    return true;
  }

  private scalar(node: Node & { type?: string | undefined; value: unknown; source?: string }, path: string):
    JsonValue | undefined {
    const offset = node.range?.[0];
    const text = String(node.value);
    if (node.type === 'PLAIN') {
      if (node.source === '' || text === '') {
        this.problem('YAML_EMPTY_VALUE', path, 'the value is empty, which YAML reads as null; write null or ""',
          offset);
        return undefined;
      }
      const r = resolvePlain(text);
      switch (r.kind) {
        case 'null':
          return null;
        case 'boolean':
          return r.value;
        case 'number':
          if (r.literal.length > this.limits.maxNumberLength) {
            this.problem('NUMBER_TOO_LONG', path, `the number has ${String(r.literal.length)} characters; the limit is `
              + String(this.limits.maxNumberLength), offset);
            return undefined;
          }
          if (beyondDouble(r.literal)) {
            this.problem('NUMBER_OUT_OF_RANGE', path, `${r.literal.slice(0, 40)} is beyond the range of a double; `
              + 'the API would store it as the string "Infinity"', offset);
            return undefined;
          }
          return new JsonNumber(r.literal);
        case 'refused':
          this.problem('YAML_AMBIGUOUS_SCALAR', path, refusal(text, r.reading), offset);
          return undefined;
        case 'string':
          return text;
      }
    }
    if (node.type === 'QUOTE_DOUBLE' && !this.escapesOk(node, path)) {
      return undefined;
    }
    if (hasLoneSurrogate(text)) {
      this.problem('INVALID_ENCODING', path, 'the string holds a lone surrogate, which cannot be encoded as UTF-8',
        offset);
      return undefined;
    }
    return text;
  }
}
