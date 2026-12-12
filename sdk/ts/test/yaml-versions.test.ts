import { readFileSync, readdirSync } from 'node:fs';
import { join } from 'node:path';
import { describe, expect, it } from 'vitest';
import { parse } from 'yaml';
import { readJson } from '../src/json/read.ts';
import { type JsonValue, toPlain } from '../src/json/value.ts';
import { emitYaml } from '../src/yaml/emit.ts';
import { prng } from './support/random.ts';
import { compileYaml } from '../src/yaml/compile.ts';
import { CASES, caseNames } from './support/corpus.ts';

const EMITTED = join(CASES, '..', 'emitted');

/** Every accepted document means the same under YAML 1.1 and the YAML 1.2 core schema as under the profile (test 9). */
describe('version independence', () => {
  const documents: [string, string][] = [];
  for (const name of caseNames) {
    try {
      readFileSync(join(CASES, `${name}.expected.json`));
      documents.push([name, readFileSync(join(CASES, `${name}.yaml`), 'utf8').replace(/^\uFEFF/, '')]);
    } catch {
      // a refused case
    }
  }
  for (const f of readdirSync(EMITTED).filter((x) => x.endsWith('.yaml'))) {
    documents.push([`emitted/${f}`, readFileSync(join(EMITTED, f), 'utf8')]);
  }
  const examples = join(CASES, '..', '..', '..', '..', 'examples', 'yaml');
  for (const f of readdirSync(examples)) {
    documents.push([`examples/${f}`, readFileSync(join(examples, f), 'utf8')]);
  }

  it('covers the corpus, the emitted sample and the examples', () => {
    expect(documents.length).toBeGreaterThan(140);
  });

  for (const [name, text] of documents) {
    it(name, () => {
      const profile = toPlain(compileYaml(text).value);
      expect(parse(text, { version: '1.1' })).toEqual(profile);
      expect(parse(text, { version: '1.2', schema: 'core' })).toEqual(profile);
    });
  }

  it('reads the emitted sample as its committed JSON', () => {
    for (const f of readdirSync(EMITTED).filter((x) => x.endsWith('.yaml'))) {
      const json = readJson(readFileSync(join(EMITTED, f.replace('.yaml', '.json')))).value;
      expect(toPlain(compileYaml(readFileSync(join(EMITTED, f), 'utf8')).value)).toEqual(toPlain(json));
    }
  });
});

/**
 * Plain scalars near the numeric forms, as values and as keys, written by hand and by the emitter: whatever the
 * profile accepts reads the same under the yaml library's YAML 1.1 and 1.2 core readers (review finding 2).
 */
describe('numeric-looking plain scalars', () => {
  it('mean the same to the YAML 1.1 and 1.2 readers, hand-written and emitted', () => {
    const alphabet = '0123456789.eE+-_:aZ~<= x';
    const r = prng(1101);
    const mismatches: string[] = [];
    const check = (text: string): void => {
      let profile: unknown;
      try {
        profile = toPlain(compileYaml(text).value);
      } catch {
        return;
      }
      for (const options of [{ version: '1.1' as const }, { version: '1.2' as const, schema: 'core' as const }]) {
        let read: unknown;
        try {
          read = parse(text, options);
        } catch {
          read = 'error';
        }
        if (JSON.stringify(read) !== JSON.stringify(profile)) {
          mismatches.push(`${JSON.stringify(text)} under ${options.version}`);
        }
      }
    };
    for (let i = 0; i < 40_000; i++) {
      let s = '';
      const n = 1 + Math.floor(r() * 6);
      for (let j = 0; j < n; j++) {
        s += alphabet.charAt(Math.floor(r() * alphabet.length));
      }
      check(`v: ${s}\n`);
      check(`${s}: 1\n`);
      check(emitYaml(new Map<string, JsonValue>([['v', s], [s, s]])));
    }
    expect(mismatches.slice(0, 20)).toEqual([]);
  });
});
