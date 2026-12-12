// ADR 0011, check-examples: every examples/*.json has a YAML and a TypeScript twin, each compiles to a value equal
// to the committed JSON (exact numbers, member order and a root $schema ignored), and the JSON's YAML emission
// compiles back to it. Needs the SDK built and `pnpm install` in examples/.
import { readdirSync, readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { load } from '../src/cli/load.ts';
import { CompileError } from '../src/errors.ts';
import { firstDifference, jsonEqual } from '../src/json/equal.ts';
import { readJson } from '../src/json/read.ts';
import type { JsonValue } from '../src/json/value.ts';
import { compileYaml } from '../src/yaml/compile.ts';
import { emitYaml } from '../src/yaml/emit.ts';

const examples = join(dirname(fileURLToPath(import.meta.url)), '..', '..', '..', 'examples');
const failures: string[] = [];

function compare(label: string, actual: JsonValue, expected: JsonValue): void {
  if (!jsonEqual(actual, expected, { ignoreRootSchema: true })) {
    failures.push(`${label}: differs from the committed JSON at ${firstDifference(actual, expected) ?? '?'}`);
  }
}

const names = readdirSync(examples).filter((f) => f.endsWith('.json') && f !== 'package.json')
  .map((f) => f.slice(0, -'.json'.length)).sort();
if (names.length === 0) {
  failures.push('no examples found');
}
for (const name of names) {
  const expected = readJson(readFileSync(join(examples, `${name}.json`))).value;
  for (const twin of [join(examples, 'yaml', `${name}.flowyard.yaml`), join(examples, 'ts', `${name}.ts`)]) {
    try {
      compare(twin, (await load(twin)).value, expected);
    } catch (e) {
      failures.push(`${twin}: ${e instanceof CompileError || e instanceof Error ? e.message : String(e)}`);
    }
  }
  try {
    compare(`${name}.json emitted as YAML`, compileYaml(emitYaml(expected)).value, expected);
  } catch (e) {
    failures.push(`${name}.json emitted as YAML: ${e instanceof Error ? e.message : String(e)}`);
  }
}
if (failures.length > 0) {
  console.error(failures.join('\n'));
  process.exit(1);
}
console.log(`check-examples: ${String(names.length)} examples, YAML and TypeScript twins equal to the committed JSON`);
