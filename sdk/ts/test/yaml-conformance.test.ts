import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { describe, expect, it } from 'vitest';
import { CompileError } from '../src/errors.ts';
import { jsonEqual } from '../src/json/equal.ts';
import { readJson } from '../src/json/read.ts';
import { writeJson } from '../src/json/write.ts';
import { compileYaml } from '../src/yaml/compile.ts';

import { CASES, caseNames } from './support/corpus.ts';

describe('YAML profile conformance (test 8)', () => {
  it('has a corpus', () => {
    expect(caseNames.length).toBeGreaterThan(90);
  });

  for (const name of caseNames) {
    it(name, () => {
      const source = new Uint8Array(readFileSync(join(CASES, `${name}.yaml`)));
      let expectedFile: string | undefined;
      try {
        expectedFile = readFileSync(join(CASES, `${name}.expected.json`), 'utf8');
      } catch {
        expectedFile = undefined;
      }
      if (expectedFile !== undefined) {
        const value = compileYaml(source).value;
        const expected = readJson(expectedFile).value;
        expect(jsonEqual(value, expected), writeJson(value)).toBe(true);
        return;
      }
      const error = JSON.parse(readFileSync(join(CASES, `${name}.error.json`), 'utf8')) as {
        code: string; path: string; line?: number; column?: number;
      };
      let thrown: unknown;
      try {
        compileYaml(source);
      } catch (e) {
        thrown = e;
      }
      expect(thrown).toBeInstanceOf(CompileError);
      const first = (thrown as CompileError).problems[0]!;
      expect(first.code, (thrown as Error).message).toBe(error.code);
      expect(first.path, (thrown as Error).message).toBe(error.path);
      if (error.line !== undefined) {
        expect({ line: first.line, column: first.column }).toEqual({ line: error.line, column: error.column });
      }
    });
  }
});
