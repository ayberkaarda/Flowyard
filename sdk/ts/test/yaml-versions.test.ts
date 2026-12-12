import { readFileSync, readdirSync } from 'node:fs';
import { join } from 'node:path';
import { describe, expect, it } from 'vitest';
import { parse } from 'yaml';
import { readJson } from '../src/json/read.ts';
import { toPlain } from '../src/json/value.ts';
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
