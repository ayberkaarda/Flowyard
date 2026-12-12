import { readFile } from 'node:fs/promises';
import { extname, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { FORMAT_VERSION, type Workflow, workflowFormat } from '../builder/workflow.ts';
import { CompileError } from '../errors.ts';
import { DEFAULT_LIMITS, type CompileLimits } from '../json/limits.ts';
import { type Parsed, readJson } from '../json/read.ts';
import type { SourceNode } from '../json/source.ts';
import type { JsonValue } from '../json/value.ts';
import { compileYaml } from '../yaml/compile.ts';

/** A compiled source: its value and, for YAML and JSON, where each part came from. */
export interface Loaded {
  readonly value: JsonValue;
  readonly source?: SourceNode;
}

/** Thrown for a source the CLI cannot use at all (usage errors: unknown extension, missing export, old Node). */
export class SourceError extends Error {
  constructor(message: string) {
    super(message);
    this.name = 'SourceError';
  }
}

const CODE = new Set(['.ts', '.mts', '.js', '.mjs']);

/** Compiles a source file by its extension. */
export async function load(file: string, options: { exportName?: string; limits?: CompileLimits } = {}):
  Promise<Loaded> {
  const ext = extname(file).toLowerCase();
  const limits = options.limits ?? DEFAULT_LIMITS;
  if (ext === '.yaml' || ext === '.yml' || ext === '.json') {
    const bytes = new Uint8Array(await readFile(file));
    const parsed: Parsed = ext === '.json' ? readJson(bytes, limits) : compileYaml(bytes, limits);
    return parsed;
  }
  if (!CODE.has(ext)) {
    throw new SourceError(`${file}: unknown source type '${ext}'; use .yaml, .yml, .json, .ts, .mts, .js or .mjs`);
  }
  if ((ext === '.ts' || ext === '.mts') && !typeStripping()) {
    throw new SourceError(`${file}: TypeScript sources need Node 22.18 or later (built-in type stripping); this is `
      + `Node ${process.versions.node}`);
  }
  const module = (await import(pathToFileURL(resolve(file)).href)) as Record<string, unknown>;
  const name = options.exportName ?? 'default';
  const exported = module[name];
  const format = workflowFormat(exported);
  if (format === undefined) {
    throw new SourceError(`${file}: the ${name === 'default' ? 'default export' : `export '${name}'`} is not a `
      + 'workflow built with @flowyard/sdk');
  }
  if (format > FORMAT_VERSION) {
    throw new SourceError(`${file}: the workflow was built with definition format ${String(format)}; this CLI `
      + `writes format ${String(FORMAT_VERSION)}. Use a newer CLI.`);
  }
  const built = exported as Workflow;
  if (typeof built.toJsonText !== 'function') {
    throw new SourceError(`${file}: the workflow object has no toJsonText()`);
  }
  // Through text, not toValue(): the workflow may come from another copy of the SDK, whose value classes are not
  // this copy's (a global CLI and a project-local SDK).
  return { value: readJson(built.toJsonText(0)).value };
}

/** Whether this Node strips TypeScript types (overridable for tests). */
export function typeStripping(): boolean {
  if (process.env.FLOWYARD_TEST_NO_TYPE_STRIPPING === '1') {
    return false;
  }
  const features = process.features as { typescript?: string | boolean };
  return features.typescript !== undefined && features.typescript !== false;
}

export { CompileError };
