import { describe, expect, it } from 'vitest';
import { jsonEqual } from '../src/json/equal.ts';
import type { JsonValue } from '../src/json/value.ts';
import { writeJson } from '../src/json/write.ts';
import { compileYaml } from '../src/yaml/compile.ts';
import { emitYaml, plainSafe } from '../src/yaml/emit.ts';
import { HARD_STRINGS, prng, randomDocument } from './support/random.ts';

describe('YAML emitter (test 10)', () => {
  it('round-trips 10,000 random documents and never writes \\/', () => {
    const r = prng(10);
    for (let i = 0; i < 10_000; i++) {
      const value = randomDocument(r);
      const text = emitYaml(value);
      expect(/(?<!\\)(?:\\\\)*\\\//.test(text), text).toBe(false);
      const back = compileYaml(text).value;
      if (!jsonEqual(back, value)) {
        expect(writeJson(back)).toBe(writeJson(value));
      }
    }
  });

  it('round-trips every hard-case string as a value and as a key', () => {
    for (const s of HARD_STRINGS) {
      const value = new Map<string, JsonValue>([['v', s], [s, [s]]]);
      expect(jsonEqual(compileYaml(emitYaml(value)).value, value), JSON.stringify(s)).toBe(true);
    }
  });

  it('writes plain only what the profile reads back as the same string', () => {
    expect(plainSafe('hello world')).toBe(true);
    expect(plainSafe('https://example.org/a')).toBe(true);
    for (const s of ['yes', 'on', '1e5', '0755', '', ' a', 'a: b', 'a #b', '- x', '{runId}', '1.2.3', 'True']) {
      expect(plainSafe(s), s).toBe(false);
    }
  });

  it('writes block style with two-space indentation', () => {
    const value = compileYaml('name: x\ntasks:\n  - key: a\n    input: {items: [1, {m: 2}], e: [], o: {}}\n').value;
    expect(emitYaml(value, ['header'])).toBe(
      '# header\nname: x\ntasks:\n  - key: a\n    input:\n      items:\n        - 1\n        - m: 2\n      e: []\n      o: {}\n');
  });
});
