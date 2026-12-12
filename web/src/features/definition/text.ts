import { CompileError, JsonNumber, quote, readJson, writeJson, type JsonValue, type Problem, type SourceNode } from '@flowyard/sdk/json';
import type { DefinitionFormat } from './format';

/**
 * A definition as text, in either format, without passing through JavaScript numbers: values are the SDK's exact
 * model (numbers keep their literals), so 9007199254740993 is shown, copied and downloaded as itself.
 */

type YamlSdk = typeof import('@flowyard/sdk/yaml');

let yamlSdk: Promise<YamlSdk> | null = null;

/** The YAML half of the SDK could not be fetched (a network failure or a new deployment's missing chunk). */
export class SdkLoadError extends Error {
  constructor(cause: unknown) {
    super("The YAML compiler didn't load.", { cause });
    this.name = 'SdkLoadError';
  }
}

/** The YAML half of the SDK, loaded on first use so the `yaml` library stays out of the entry chunk. */
export function loadYamlSdk(): Promise<YamlSdk> {
  yamlSdk ??= import('@flowyard/sdk/yaml').catch((error: unknown) => {
    yamlSdk = null;
    throw new SdkLoadError(error);
  });
  return yamlSdk;
}

/** One line of compact JSON: `{ "a": 1, "b": [1, 2] }`, literals as written. */
export function compactExact(value: JsonValue): string {
  if (value === null) return 'null';
  if (typeof value === 'boolean') return value ? 'true' : 'false';
  if (typeof value === 'string') return quote(value);
  if (value instanceof JsonNumber) return value.literal;
  if (Array.isArray(value)) return value.length ? `[${value.map(compactExact).join(', ')}]` : '[]';
  return value.size ? `{ ${[...value].map(([k, v]) => `${quote(k)}: ${compactExact(v)}`).join(', ')} }` : '{}';
}

const WRAP_AT = 78;

/** An object as `{ "a": 1, "b": 2 }`, continued on indented lines once a line gets long. */
function wrapExact(value: JsonValue, indent: number): string {
  if (!(value instanceof Map)) return compactExact(value);
  const parts = [...value].map(([k, v]) => `${quote(k)}: ${compactExact(v)}`);
  if (parts.length === 0) return '{}';
  const lines: string[] = [];
  let line = '{ ';
  parts.forEach((part, i) => {
    const piece = part + (i < parts.length - 1 ? ',' : ' }');
    const fresh = line === '{ ' || line.trim() === '';
    if (!fresh && line.length + 1 + piece.length > WRAP_AT) {
      lines.push(line.trimEnd());
      line = `${' '.repeat(indent)}${piece}`;
    } else {
      line = fresh ? `${line}${piece}` : `${line} ${piece}`;
    }
  });
  lines.push(line);
  return lines.join('\n');
}

/**
 * JSON laid out the way people read a definition: top-level members on their own lines and one task per line
 * (wrapped when long), so a task and its dependencies stay together. Ends with a line break.
 */
export function formatDefinitionJson(value: JsonValue): string {
  if (!(value instanceof Map)) return `${compactExact(value)}\n`;
  const entries = [...value];
  const body = entries.map(([key, member], index) => {
    const comma = index < entries.length - 1 ? ',' : '';
    if (key === 'tasks' && Array.isArray(member) && member.length > 0) {
      const tasks = member.map((t, i) => `    ${wrapExact(t, 6)}${i < member.length - 1 ? ',' : ''}`);
      return `  "tasks": [\n${tasks.join('\n')}\n  ]${comma}`;
    }
    return `  ${quote(key)}: ${compactExact(member)}${comma}`;
  });
  return `{\n${body.join('\n')}\n}\n`;
}

/** The text of a value in a format. YAML needs the SDK's YAML half, loaded by the caller. */
export function renderDefinition(value: JsonValue, format: DefinitionFormat, yaml: YamlSdk | null, header: readonly string[] = []): string | null {
  if (format === 'json') return formatDefinitionJson(value);
  return yaml ? yaml.emitYaml(value, header) : null;
}

/** A source that compiled: its value, where each part came from, and the JSON text to send. */
export interface Compiled {
  ok: true;
  value: JsonValue;
  source: SourceNode;
  json: string;
}

export interface Refused {
  ok: false;
  problems: readonly Problem[];
}

/**
 * Compiles editor text. JSON is read exactly (duplicates refused, numbers kept) and sent as typed; YAML is compiled
 * under the Flowyard profile and sent as the compact JSON of its value.
 */
export async function compileDefinition(text: string, format: DefinitionFormat): Promise<Compiled | Refused> {
  try {
    if (format === 'json') {
      const parsed = readJson(text);
      return { ok: true, value: parsed.value, source: parsed.source, json: text };
    }
    const { compileYaml } = await loadYamlSdk();
    const parsed = compileYaml(text);
    return { ok: true, value: parsed.value, source: parsed.source, json: writeJson(parsed.value, 0) };
  } catch (error) {
    if (error instanceof CompileError) return { ok: false, problems: error.problems };
    throw error;
  }
}

/**
 * The same definition in the other format, exactly: valid text is converted, anything else is refused with the
 * compile problems (and the editor keeps its text and format).
 */
export async function convertDefinition(text: string, from: DefinitionFormat, to: DefinitionFormat): Promise<{ ok: true; text: string } | Refused> {
  const compiled = await compileDefinition(text, from);
  if (!compiled.ok) return compiled;
  const yaml = to === 'yaml' ? await loadYamlSdk() : null;
  return { ok: true, text: renderDefinition(compiled.value, to, yaml) ?? '' };
}
