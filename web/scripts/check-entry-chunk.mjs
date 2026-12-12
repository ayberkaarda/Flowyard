// Gate A10 (ADR 0011): the `yaml` library must not be in the dashboard's entry chunk. The YAML half of the SDK is
// imported on first use by the Register and Workflows pages, so it has to stay in a chunk of its own.
//
// Reads the build manifest of `vite build --manifest`, follows the entry's static imports (not its dynamic ones) and
// fails when any chunk reached that way is the yaml library or contains its code. It also fails when no lazily
// loaded chunk holds the library, so the check cannot pass by not finding it at all.
import { readFileSync } from 'node:fs';
import { join } from 'node:path';

const outDir = process.argv[2] ?? 'dist';
const manifest = JSON.parse(readFileSync(join(outDir, '.vite', 'manifest.json'), 'utf8'));

// Strings that only the yaml library's code contains (its error class and one of its composer's messages).
const MARKERS = ['YAMLParseError', 'Implicit map keys need to be followed by map values'];
const isYamlModule = (key) => /node_modules[\\/](?:\.pnpm[\\/])?yaml[@\\/]|sdk[\\/]ts[\\/]dist[\\/]yaml[\\/]/.test(key);
const holdsYaml = (file) => MARKERS.some((m) => readFileSync(join(outDir, file), 'utf8').includes(m));

const entries = Object.entries(manifest).filter(([, chunk]) => chunk.isEntry);
if (entries.length === 0) throw new Error(`no entry chunk in ${outDir}/.vite/manifest.json`);

const reached = new Set();
const visit = (key) => {
  if (reached.has(key)) return;
  reached.add(key);
  for (const next of manifest[key]?.imports ?? []) visit(next);
};
for (const [key] of entries) visit(key);

const failures = [];
let entryBytes = 0;
for (const key of reached) {
  const chunk = manifest[key];
  entryBytes += readFileSync(join(outDir, chunk.file)).length;
  if (isYamlModule(key) || (chunk.src && isYamlModule(chunk.src))) failures.push(`${key} is statically imported by the entry`);
  else if (holdsYaml(chunk.file)) failures.push(`${chunk.file} (${key}) contains the yaml library`);
}

const lazy = Object.entries(manifest).filter(([key, chunk]) => !reached.has(key) && chunk.file.endsWith('.js') && holdsYaml(chunk.file));
if (lazy.length === 0) failures.push('no lazily loaded chunk holds the yaml library; the check would prove nothing');

const kib = (n) => `${(n / 1024).toFixed(1)} KiB`;
console.log(`entry and its static imports: ${String(reached.size)} chunks, ${kib(entryBytes)}`);
for (const [key, chunk] of lazy) console.log(`yaml, loaded on demand: ${chunk.file} (${key}), ${kib(readFileSync(join(outDir, chunk.file)).length)}`);

if (failures.length > 0) {
  for (const f of failures) console.error(`FAIL ${f}`);
  process.exit(1);
}
console.log('ok: the yaml library is not in the entry chunk');
