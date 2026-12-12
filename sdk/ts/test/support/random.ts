import { JsonNumber, type JsonValue } from '../../src/json/value.ts';

/** Strings that are easy to get wrong in YAML (ADR 0011, test 10). */
export const HARD_STRINGS: readonly string[] = [
  'yes', 'No', 'ON', 'off', 'y', 'n', '~', 'null', 'Null', 'true', 'False', '', ' a', 'a ', 'a: b', 'a:', 'a #b',
  '#a', '- x', '-', '? x', '?', ':', '0755', '017', '0x1F', '0o17', '0b101', '1e5', '1.0e5', '1_000', '+5', '-0',
  '.5', '5.', '1.2.3', '2026-12-12', '2026-12-12T10:00:00Z', '1:30', '1:30.5', '.inf', '-.Inf', '.nan', '<<', '=',
  '{runId}', '{runId}:{taskKey}', '${item.millis}', '$${x}', '[a]', '*x', '&x', '!x', '%x', '@x', '`x', '|', '>',
  '"q"', "'q'", 'a\\b', '/', 'a/b', 'https://example.org/a?b=c#d', 'tab\there', 'line\nbreak', 'cr\rlf',
  '\u0085', '\u2028', '\u2029', '\u007f', '\u0080', '﻿', '\u0000', '\u0007', 'café', '\u{1F600}',
  'a  b', 'a,b', 'a[b]', 'a{b}', 'x: y: z', '- - x', '123abc', 'abc123', '0', '00', '1', '-1', '1.5', 'NaN',
  'Infinity', 'true ', ' true', 'TRUE', 'yes!', 'key=value',
];

/** A small deterministic generator (mulberry32). */
export function prng(seed: number): () => number {
  let a = seed >>> 0;
  return () => {
    a = (a + 0x6d2b79f5) >>> 0;
    let t = a;
    t = Math.imul(t ^ (t >>> 15), t | 1);
    t ^= t + Math.imul(t ^ (t >>> 7), t | 61);
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

const NUMBERS = ['0', '-0', '1', '-17', '9007199254740993', '0.1', '1.5', '-2.25', '1.0e+5', '1e5', '1E-7',
  '123456789012345678901234567890', '0.1000000000000000055', '1.0e+300'];

function randomString(r: () => number): string {
  if (r() < 0.5) {
    return HARD_STRINGS[Math.floor(r() * HARD_STRINGS.length)] ?? '';
  }
  const alphabet = 'abc XYZ09_-.:/#${}[],"\'\\\n\té\u2028';
  let s = '';
  const n = Math.floor(r() * 12);
  for (let i = 0; i < n; i++) {
    s += alphabet.charAt(Math.floor(r() * alphabet.length));
  }
  return s;
}

/** A random JSON value of bounded depth and size. */
export function randomValue(r: () => number, depth = 0): JsonValue {
  const k = r();
  if (depth >= 4 || k < 0.45) {
    const s = r();
    if (s < 0.1) {
      return null;
    }
    if (s < 0.2) {
      return r() < 0.5;
    }
    if (s < 0.4) {
      return new JsonNumber(NUMBERS[Math.floor(r() * NUMBERS.length)] ?? '0');
    }
    return randomString(r);
  }
  const size = Math.floor(r() * 5);
  if (k < 0.7) {
    return Array.from({ length: size }, () => randomValue(r, depth + 1));
  }
  const m = new Map<string, JsonValue>();
  for (let i = 0; i < size; i++) {
    m.set(randomString(r), randomValue(r, depth + 1));
  }
  return m;
}

/** A random value with a mapping at the root, as definitions have. */
export function randomDocument(r: () => number): Map<string, JsonValue> {
  const m = new Map<string, JsonValue>();
  const size = 1 + Math.floor(r() * 5);
  for (let i = 0; i < size; i++) {
    m.set(randomString(r), randomValue(r, 1));
  }
  return m;
}
