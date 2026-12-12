// ADR 0011 package checks: exactly one runtime dependency (yaml), private, the builder entry importing nothing outside
// the package, and every pattern of the committed schema valid as an ECMAScript regular expression with the u flag
// (editors run them there).
import { readFileSync } from 'node:fs';
import { dirname, join, relative } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = join(dirname(fileURLToPath(import.meta.url)), '..');
const failures: string[] = [];
const pkg = JSON.parse(readFileSync(join(root, 'package.json'), 'utf8')) as {
  private?: boolean; dependencies?: Record<string, string>;
};
const deps = Object.keys(pkg.dependencies ?? {});
if (deps.length !== 1 || deps[0] !== 'yaml') {
  failures.push(`dependencies must be exactly yaml, not ${deps.join(', ')}`);
}
if (pkg.private !== true) {
  failures.push('package.json must be private');
}

// The builder entry: dist/index.js and everything it imports, transitively, stay inside dist/ and import no package.
const dist = join(root, 'dist');
const seen = new Set<string>();
const visit = (file: string): void => {
  if (seen.has(file)) {
    return;
  }
  seen.add(file);
  const text = readFileSync(file, 'utf8');
  for (const m of text.matchAll(/(?:import|export)\s[^'"]*?from\s+['"]([^'"]+)['"]|import\(['"]([^'"]+)['"]\)/g)) {
    const spec = m[1] ?? m[2] ?? '';
    if (!spec.startsWith('.')) {
      failures.push(`${relative(dist, file)} imports ${spec}; the builder entry imports nothing outside the package`);
      continue;
    }
    visit(join(dirname(file), spec));
  }
};
visit(join(dist, 'index.js'));

const schema = readFileSync(join(root, '..', '..', 'schema', 'workflow-definition.schema.json'), 'utf8');
let patterns = 0;
const walk = (node: unknown): void => {
  if (Array.isArray(node)) {
    node.forEach(walk);
  } else if (typeof node === 'object' && node !== null) {
    for (const [k, v] of Object.entries(node)) {
      if (k === 'pattern' && typeof v === 'string') {
        patterns++;
        try {
          new RegExp(v, 'u');
        } catch (e) {
          failures.push(`schema pattern ${v} is not a valid ECMAScript regular expression: ${String(e)}`);
        }
      } else {
        walk(v);
      }
    }
  }
};
walk(JSON.parse(schema));
if (failures.length > 0) {
  console.error(failures.join('\n'));
  process.exit(1);
}
console.log(`check-package: yaml only, private, builder entry self-contained (${String(seen.size)} modules), `
  + `${String(patterns)} schema patterns valid with the u flag`);
