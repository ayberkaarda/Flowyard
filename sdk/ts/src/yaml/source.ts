import type { CompileLimits } from '../json/limits.ts';
import { DEFAULT_LIMITS } from '../json/limits.ts';
import { type Parsed, readJson } from '../json/read.ts';
import { compileYaml } from './compile.ts';

export type SourceFormat = 'yaml' | 'json';

/** Compiles a YAML or JSON source text (as the dashboard and the CLI do for files that are not code). */
export function compileSource(text: string | Uint8Array, format: SourceFormat,
  limits: CompileLimits = DEFAULT_LIMITS): Parsed {
  return format === 'yaml' ? compileYaml(text, limits) : readJson(text, limits);
}
