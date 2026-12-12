import { sameNumber } from './decimal.ts';
import { JsonNumber, type JsonValue } from './value.ts';

/**
 * Equality of compiled definitions (ADR 0011): same type; arrays element by element in order; objects with the same
 * member names and equal values, member order ignored; strings code unit by code unit; numbers by exact decimal
 * value. With `ignoreRootSchema`, a root-level `$schema` member is ignored, as the API ignores it.
 */
export function jsonEqual(a: JsonValue, b: JsonValue, options: { ignoreRootSchema?: boolean } = {}): boolean {
  if (options.ignoreRootSchema === true && a instanceof Map && b instanceof Map) {
    const strip = (m: Map<string, JsonValue>): Map<string, JsonValue> =>
      new Map([...m].filter(([k]) => k !== '$schema'));
    return equal(strip(a), strip(b));
  }
  return equal(a, b);
}

function equal(a: JsonValue, b: JsonValue): boolean {
  if (a instanceof JsonNumber || b instanceof JsonNumber) {
    return a instanceof JsonNumber && b instanceof JsonNumber && sameNumber(a, b);
  }
  if (Array.isArray(a) || Array.isArray(b)) {
    return Array.isArray(a) && Array.isArray(b) && a.length === b.length && a.every((v, i) => equal(v, b[i] ?? null));
  }
  if (a instanceof Map || b instanceof Map) {
    if (!(a instanceof Map) || !(b instanceof Map) || a.size !== b.size) {
      return false;
    }
    for (const [k, v] of a) {
      const other = b.get(k);
      if (other === undefined || !equal(v, other)) {
        return false;
      }
    }
    return true;
  }
  return a === b;
}

/** The first difference between two values as a path, or null when they are equal; for error messages. */
export function firstDifference(a: JsonValue, b: JsonValue, path = ''): string | null {
  if (equal(a, b)) {
    return null;
  }
  if (Array.isArray(a) && Array.isArray(b) && a.length === b.length) {
    for (let i = 0; i < a.length; i++) {
      const d = firstDifference(a[i] ?? null, b[i] ?? null, `${path}[${String(i)}]`);
      if (d !== null) {
        return d;
      }
    }
  }
  if (a instanceof Map && b instanceof Map) {
    for (const k of new Set([...a.keys(), ...b.keys()])) {
      const x = a.get(k);
      const y = b.get(k);
      const p = path === '' ? k : `${path}.${k}`;
      if (x === undefined || y === undefined) {
        return p;
      }
      const d = firstDifference(x, y, p);
      if (d !== null) {
        return d;
      }
    }
  }
  return path === '' ? '(root)' : path;
}
