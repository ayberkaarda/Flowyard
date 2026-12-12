// The SDK's version is the repository's (ADR 0011): sdk/ts/package.json against the Gradle build.
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = join(dirname(fileURLToPath(import.meta.url)), '..');
const pkg = JSON.parse(readFileSync(join(root, 'package.json'), 'utf8')) as { version: string };
const gradle = readFileSync(join(root, '..', '..', 'build.gradle.kts'), 'utf8');
const m = /version\s*=\s*"([^"]+)"/.exec(gradle);
if (m === null || m[1] !== pkg.version) {
  console.error(`sdk/ts/package.json has version ${pkg.version}; build.gradle.kts has ${m?.[1] ?? 'none'}`);
  process.exit(1);
}
console.log(`check-version: ${pkg.version}`);
