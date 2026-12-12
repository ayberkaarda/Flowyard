import { readJson, type JsonValue } from '@flowyard/sdk/json';
import { downloadName, type DefinitionFormat } from './format';
import { renderDefinition, type loadYamlSdk } from './text';

type YamlSdk = Awaited<ReturnType<typeof loadYamlSdk>>;

/**
 * The exact value of a stored definition: from the API's text when there is one (numbers keep their literals),
 * otherwise from the parsed object (already rounded by `JSON.parse`, the best that is left). Null when unreadable.
 */
export function storedValue(definitionText: string | null | undefined, parsed: unknown): JsonValue | null {
  try {
    if (definitionText) return readJson(definitionText).value;
    return parsed === undefined ? null : readJson(JSON.stringify(parsed)).value;
  } catch {
    return null;
  }
}

/** A stored version as a file: the YAML names its source in a comment, as the CLI's export does. */
export function definitionFile(
  value: JsonValue,
  name: string,
  version: number,
  format: DefinitionFormat,
  yaml: YamlSdk | null,
): { fileName: string; text: string; type: string } | null {
  const header = [`${name} version ${version}, stored form (defaults filled in)`];
  const text = renderDefinition(value, format, yaml, format === 'yaml' ? header : []);
  if (text === null) return null;
  return { fileName: downloadName(name, version, format), text, type: format === 'yaml' ? 'application/yaml' : 'application/json' };
}

/** Saves text as a file through a temporary link (no window opens). */
export function saveFile(fileName: string, text: string, type: string): void {
  const url = URL.createObjectURL(new Blob([text], { type: `${type};charset=utf-8` }));
  const link = document.createElement('a');
  link.href = url;
  link.download = fileName;
  link.rel = 'noopener';
  document.body.appendChild(link);
  link.click();
  link.remove();
  setTimeout(() => {
    URL.revokeObjectURL(url);
  }, 0);
}
