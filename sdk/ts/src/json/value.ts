/**
 * The JSON value model of the compiler. Numbers keep their literal text, so a definition never passes through
 * JavaScript numbers (`9007199254740993` stays itself); objects are `Map`s, which keep member order and accept any
 * member name.
 */
export type JsonValue = null | boolean | string | JsonNumber | JsonValue[] | JsonObject;

export type JsonObject = Map<string, JsonValue>;

/** A JSON number, kept as its literal. */
export class JsonNumber {
  readonly literal: string;

  constructor(literal: string) {
    if (!NUMBER.test(literal)) {
      throw new Error(`not a JSON number: ${literal}`);
    }
    this.literal = literal;
  }

  /** The nearest JavaScript number (lossy for literals a double cannot hold). */
  toNumber(): number {
    return Number(this.literal);
  }

  toString(): string {
    return this.literal;
  }
}

/** The JSON number grammar. */
export const NUMBER = /^-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][-+]?[0-9]+)?$/;

export function isObject(value: JsonValue | undefined): value is JsonObject {
  return value instanceof Map;
}

export function isNumber(value: JsonValue | undefined): value is JsonNumber {
  return value instanceof JsonNumber;
}

/** Appends a member to a path in the API's syntax (`a` at the root, `.a` below it). */
export function member(path: string, name: string): string {
  return path === '' ? name : `${path}.${name}`;
}

/** Appends an index to a path in the API's syntax. */
export function index(path: string, i: number): string {
  return `${path}[${String(i)}]`;
}

/** A plain JavaScript value for display or `JSON.stringify` (numbers become doubles; lossy for exact literals). */
export function toPlain(value: JsonValue): unknown {
  if (value instanceof JsonNumber) {
    return value.toNumber();
  }
  if (Array.isArray(value)) {
    return value.map(toPlain);
  }
  if (value instanceof Map) {
    const out: Record<string, unknown> = {};
    for (const [k, v] of value) {
      Object.defineProperty(out, k, { value: toPlain(v), enumerable: true, writable: true, configurable: true });
    }
    return out;
  }
  return value;
}

/** True when the string holds a lone surrogate, which cannot be encoded as UTF-8. */
export function hasLoneSurrogate(s: string): boolean {
  return /[\uD800-\uDBFF](?![\uDC00-\uDFFF])|(?<![\uD800-\uDBFF])[\uDC00-\uDFFF]/.test(s);
}
