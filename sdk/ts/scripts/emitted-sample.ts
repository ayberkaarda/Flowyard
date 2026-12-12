// Writes (or with --check, verifies) about 100 documents emitted by the YAML emitter, with their JSON, under
// schema/conformance/yaml/emitted/. The Java YAML 1.1 cross-check reads them (ADR 0011, test 6), so "means the same
// to a YAML 1.1 reader" is checked for the emitter's output too. Includes every hard-case string of test 10.
import { mkdirSync, readFileSync, readdirSync, writeFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import type { JsonValue } from '../src/json/value.ts';
import { writeJson } from '../src/json/write.ts';
import { emitYaml } from '../src/yaml/emit.ts';
import { HARD_STRINGS, prng, randomDocument } from '../test/support/random.ts';

const dir = join(dirname(fileURLToPath(import.meta.url)), '..', '..', '..', 'schema', 'conformance', 'yaml', 'emitted');
const check = process.argv.includes('--check');

const documents: Map<string, JsonValue>[] = [];
// The hard cases, ten per document, as values and as keys.
for (let i = 0; i < HARD_STRINGS.length; i += 10) {
  const m = new Map<string, JsonValue>();
  for (const s of HARD_STRINGS.slice(i, i + 10)) {
    if (s.includes('\u0000')) {
      continue;
    }
    m.set(`k${String(m.size)}`, s);
    m.set(s === '' ? 'empty' : s, [s]);
  }
  documents.push(m);
}
const r = prng(2011);
while (documents.length < 100) {
  documents.push(randomDocument(r));
}

const files = new Map<string, string>();
documents.forEach((doc, i) => {
  const n = String(i).padStart(3, '0');
  files.set(`${n}.yaml`, emitYaml(doc));
  files.set(`${n}.json`, writeJson(doc));
});

if (check) {
  const existing = readdirSync(dir).sort();
  const failures = existing.length !== files.size ? [`${String(existing.length)} files, expected ${String(files.size)}`]
    : [...files].filter(([name, text]) => readFileSync(join(dir, name), 'utf8').replace(/\r\n/g, '\n') !== text)
      .map(([name]) => `${name} differs`);
  if (failures.length > 0) {
    console.error(`emitted sample out of date (run pnpm emitted-sample): ${failures.join(', ')}`);
    process.exit(1);
  }
  console.log(`emitted-sample: ${String(documents.length)} documents current`);
} else {
  mkdirSync(dir, { recursive: true });
  for (const [name, text] of files) {
    writeFileSync(join(dir, name), text, 'utf8');
  }
  console.log(`emitted-sample: wrote ${String(documents.length)} documents`);
}
