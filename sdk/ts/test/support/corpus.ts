import { readdirSync } from 'node:fs';
import { join } from 'node:path';

/** The YAML conformance corpus shared with the Java YAML 1.1 cross-check. */
export const CASES = join(import.meta.dirname, '..', '..', '..', '..', 'schema', 'conformance', 'yaml', 'cases');

export const caseNames = readdirSync(CASES).filter((f) => f.endsWith('.yaml')).map((f) => f.slice(0, -5)).sort();
