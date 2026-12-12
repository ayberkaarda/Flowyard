import type { DryRunResult } from '../../api/types';
import type { DefinitionFormat } from '../definition/format';
import type { Finding } from './marks';

const COUNT = ['No', 'One', 'Two', 'Three', 'Four', 'Five', 'Six', 'Seven', 'Eight', 'Nine'];

/** "Two problems in this definition." */
export function problemsHeadline(n: number): string {
  return `${COUNT[n] ?? String(n)} problems in this definition.`;
}

const COMPILE_HEADLINES: Record<string, string> = {
  YAML_ALIAS: "Anchors and aliases aren't part of the profile.",
  YAML_DUPLICATE_KEY: 'A key appears twice.',
  JSON_DUPLICATE_KEY: 'A member appears twice.',
  YAML_SYNTAX: "This isn't valid YAML.",
  JSON_SYNTAX: "This isn't valid JSON.",
  YAML_TAG: "Tags aren't part of the profile.",
  YAML_DIRECTIVE: "Directives aren't part of the profile.",
  YAML_MULTIPLE_DOCUMENTS: 'One document per definition.',
  YAML_NON_STRING_KEY: 'Every key must be text.',
  YAML_EMPTY_VALUE: 'A value is missing.',
  YAML_ESCAPE: 'An escape reads two ways.',
  YAML_LINE_BREAK: 'A line break reads two ways.',
  YAML_ROOT: 'A definition is a mapping.',
  NUMBER_OUT_OF_RANGE: 'A number is out of range.',
  NUMBER_TOO_LONG: 'A number is too long.',
  TOO_DEEP: 'The definition nests too deeply.',
  TOO_LARGE: 'The definition is too large.',
  INVALID_ENCODING: "The text isn't UTF-8.",
};

/** The scalar an ambiguity message is about: `'yes' is a boolean in YAML 1.1 …` gives `yes`. */
export function ambiguousText(message: string): string | null {
  return /^'(.*?)' is /.exec(message)?.[1] ?? null;
}

/** The headline of a refusal found in the browser: the problem in plain words. */
export function compileHeadline(findings: readonly Finding[], format: DefinitionFormat): string {
  const codes = new Set(findings.map((f) => f.code));
  const first = findings[0];
  if (codes.size > 1) return problemsHeadline(findings.length);
  if (first?.code === 'YAML_AMBIGUOUS_SCALAR') {
    const text = ambiguousText(first.message);
    return findings.length === 1 && text !== null ? `“${text}” reads two ways.` : 'Some values read two ways.';
  }
  return (first && COMPILE_HEADLINES[first.code]) ?? (format === 'yaml' ? "This YAML can't be compiled." : "This isn't valid JSON.");
}

/** What a refused scalar means to each reader, and how to write it instead (for the "reads two ways" table). */
export interface Readings {
  shown: string;
  rows: { reader: string; reads: string }[];
  instead: string[];
}

const TRUE = /^(?:y|Y|yes|Yes|YES|on|On|ON|True|TRUE)$/;
const FALSE = /^(?:n|N|no|No|NO|off|Off|OFF|False|FALSE)$/;
const NULL = /^(?:~|Null|NULL)$/;

export function readings(finding: Finding): Readings | null {
  if (finding.code !== 'YAML_AMBIGUOUS_SCALAR') return null;
  const text = ambiguousText(finding.message);
  const reading = /' is (.+?) and a string elsewhere/.exec(finding.message)?.[1];
  if (text === null || !reading) return null;
  const key = /(?:^|\.)([^.[\]]+)$/.exec(finding.path)?.[1];
  // A key that is itself the refused scalar (`on: …`) has no key of its own to show.
  const prefix = key && key !== text ? `${key}: ` : '';
  const typed = TRUE.test(text) ? 'true' : FALSE.test(text) ? 'false' : NULL.test(text) ? 'null' : null;
  const reader = /YAML 1\.2/.test(reading) ? 'YAML 1.2' : /common YAML 1\.1 readers/.test(reading) ? 'YAML 1.1 readers' : /YAML 1\.1/.test(reading) ? 'YAML 1.1' : 'YAML';
  const other = reader === 'YAML 1.2' ? 'YAML 1.1' : reader === 'YAML' ? 'JSON' : 'YAML 1.2';
  const what = typed ?? reading.replace(/ in (?:common )?YAML.*$/, '');
  return {
    shown: `${prefix}${text}`,
    rows: [
      { reader, reads: what },
      { reader: other, reads: JSON.stringify(text) },
    ],
    instead: [`${prefix}${JSON.stringify(text)}`, ...(typed && prefix ? [`${prefix}${typed}`] : [])],
  };
}

export const AMBIGUOUS_HINT = 'Flowyard only accepts YAML that every reader sees the same way. It refuses rather than guesses, and never rewrites a value.';

/** What registering would do, as the Check result's headline says it. */
export function outcomeTitle(result: DryRunResult): string {
  if (result.outcome === 'new-workflow') return `Registering creates ${result.name}.`;
  if (result.outcome === 'unchanged') return 'Nothing would change.';
  return `Registering makes version ${String(result.version)}.`;
}
