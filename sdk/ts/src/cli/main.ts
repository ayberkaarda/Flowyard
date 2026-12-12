#!/usr/bin/env node
import { readFileSync } from 'node:fs';
import { run } from './run.ts';

// Node announces type stripping with an experimental warning when a .ts source is imported; the CLI's output stays
// clean. Every other warning is still printed.
process.removeAllListeners('warning');
process.on('warning', (warning) => {
  if (warning.name === 'ExperimentalWarning' && /type stripping/i.test(warning.message)) {
    return;
  }
  process.stderr.write(`${warning.name}: ${warning.message}\n`);
});

const pkg = JSON.parse(readFileSync(new URL('../../package.json', import.meta.url), 'utf8')) as { version: string };

const code = await run(process.argv.slice(2), {
  out: (text) => process.stdout.write(text),
  err: (text) => process.stderr.write(text),
  env: process.env,
}, pkg.version);
process.exitCode = code;
