import { describe, expect, it } from 'vitest';
import { CompileError } from '../src/errors.ts';
import { jsonEqual } from '../src/json/equal.ts';
import { readJson } from '../src/json/read.ts';
import { JsonNumber } from '../src/json/value.ts';
import { writeJson } from '../src/json/write.ts';

function problem(text: string): { code: string; path: string; line?: number; column?: number } {
  try {
    readJson(text);
  } catch (e) {
    if (e instanceof CompileError) {
      return e.problems[0]!;
    }
    throw e;
  }
  throw new Error('no problem');
}

describe('exact JSON', () => {
  it('keeps number literals through reading and writing (test 11)', () => {
    const text = '{"a": 9007199254740993, "b": 0.1000000000000000055, "c": -0, "d": 1.0e+300, "e": 1E-7}';
    const value = readJson(text).value;
    expect(writeJson(value, 0)).toBe('{"a":9007199254740993,"b":0.1000000000000000055,"c":-0,"d":1.0e+300,"e":1E-7}');
  });

  it('refuses literals beyond the double range and over-long ones', () => {
    expect(problem('{"a": 1.0e+400}')).toMatchObject({ code: 'NUMBER_OUT_OF_RANGE', path: 'a' });
    expect(problem(`{"a": ${'1'.repeat(1001)}}`)).toMatchObject({ code: 'NUMBER_TOO_LONG', path: 'a' });
    expect(readJson(`{"a": ${'1'.repeat(1000)}}`).value).toBeInstanceOf(Map);
  });

  it('refuses duplicate members with the path and position of the second one (test 12)', () => {
    expect(problem('{"tasks": [{"key": "a",\n "key": "b"}]}')).toEqual(expect.objectContaining({
      code: 'JSON_DUPLICATE_KEY', path: 'tasks[0].key', line: 2, column: 2 }));
  });

  it('refuses lone surrogates and reports syntax errors with positions', () => {
    expect(problem('{"a": "\\ud800"}')).toMatchObject({ code: 'INVALID_ENCODING', path: 'a' });
    expect(problem('{"a": tru}')).toMatchObject({ code: 'JSON_SYNTAX', line: 1, column: 7 });
    expect(problem('{"a": 1} x')).toMatchObject({ code: 'JSON_SYNTAX' });
  });

  it('refuses non-UTF-8 bytes and accepts a leading byte order mark', () => {
    expect(() => readJson(new Uint8Array([0xff, 0xfe, 0x7b, 0x00, 0x7d, 0x00]))).toThrow(CompileError);
    expect(readJson(new Uint8Array([0xef, 0xbb, 0xbf, 0x7b, 0x7d])).value).toEqual(new Map());
  });

  it('compares numbers by exact decimal value and objects without member order', () => {
    const n = (s: string): JsonNumber => new JsonNumber(s);
    expect(jsonEqual(n('1.50'), n('1.5'))).toBe(true);
    expect(jsonEqual(n('1e2'), n('100'))).toBe(true);
    expect(jsonEqual(n('-0'), n('0'))).toBe(true);
    expect(jsonEqual(n('9007199254740993'), n('9007199254740992'))).toBe(false);
    expect(jsonEqual(readJson('{"a":1,"b":[1,2]}').value, readJson('{"b":[1,2],"a":1.0}').value)).toBe(true);
    expect(jsonEqual(readJson('{"a":[1,2]}').value, readJson('{"a":[2,1]}').value)).toBe(false);
    expect(jsonEqual(readJson('{"$schema":"x","a":1}').value, readJson('{"a":1}').value,
      { ignoreRootSchema: true })).toBe(true);
    expect(jsonEqual(readJson('{"$schema":"x","a":1}').value, readJson('{"a":1}').value)).toBe(false);
  });
});
