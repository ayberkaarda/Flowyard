import { useCallback, useSyncExternalStore } from 'react';

/** How a definition is written and shown: the API's JSON, or YAML compiled in the browser. */
export type DefinitionFormat = 'json' | 'yaml';

/** One choice per browser, shared by the Register and Workflows pages. */
export const FORMAT_STORAGE_KEY = 'flowyard.definition-format';

const listeners = new Set<() => void>();

export function readFormat(): DefinitionFormat {
  try {
    return localStorage.getItem(FORMAT_STORAGE_KEY) === 'yaml' ? 'yaml' : 'json';
  } catch {
    return 'json';
  }
}

export function writeFormat(format: DefinitionFormat): void {
  try {
    localStorage.setItem(FORMAT_STORAGE_KEY, format);
  } catch {
    // Storage may be refused (private windows); the choice then lasts for this page only.
  }
  for (const listener of listeners) listener();
}

function subscribe(listener: () => void): () => void {
  listeners.add(listener);
  const onStorage = (event: StorageEvent) => {
    if (event.key === FORMAT_STORAGE_KEY) listener();
  };
  window.addEventListener('storage', onStorage);
  return () => {
    listeners.delete(listener);
    window.removeEventListener('storage', onStorage);
  };
}

/** The remembered format and a setter that remembers a new one (other tabs follow). */
export function useDefinitionFormat(): [DefinitionFormat, (format: DefinitionFormat) => void] {
  const format = useSyncExternalStore(subscribe, readFormat, () => 'json' as const);
  const set = useCallback((next: DefinitionFormat) => {
    writeFormat(next);
  }, []);
  return [format, set];
}

export const FORMAT_LABEL: Record<DefinitionFormat, string> = { json: 'JSON', yaml: 'YAML' };

/** `etl-nightly-v3.json` or `etl-nightly-v3.flowyard.yaml`: the suffix editors associate with the schema. */
export function downloadName(name: string, version: number, format: DefinitionFormat): string {
  // Workflow names are [A-Za-z0-9._-]; anything else would not belong in a file name.
  return `${name.replace(/[^A-Za-z0-9._-]/g, '_')}-v${version}${format === 'yaml' ? '.flowyard.yaml' : '.json'}`;
}
