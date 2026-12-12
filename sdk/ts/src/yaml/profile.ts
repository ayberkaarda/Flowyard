/**
 * Scalar resolution of the Flowyard YAML profile (ADR 0011). A plain scalar is a non-string only in a form that
 * YAML 1.1, the YAML 1.2 core schema and JSON all read as the same value; a plain scalar that any of them would read
 * as something other than a string, in any other form, is refused with both readings and the fix.
 */
export type Resolution =
  | { readonly kind: 'null' }
  | { readonly kind: 'boolean'; readonly value: boolean }
  | { readonly kind: 'number'; readonly literal: string }
  | { readonly kind: 'string' }
  | { readonly kind: 'refused'; readonly reading: string };

const INTEGER = /^-?(?:0|[1-9][0-9]*)$/;
const FRACTION = /^-?(?:0|[1-9][0-9]*)\.[0-9]+(?:[eE][-+][0-9]+)?$/;

/** Forms some YAML version or common implementation reads as non-strings, with that reading. */
export const REFUSED: readonly { readonly pattern: RegExp; readonly reading: string; readonly source: string }[] = [
  { pattern: /^(?:y|Y|yes|Yes|YES|n|N|no|No|NO|on|On|ON|off|Off|OFF)$/, reading: 'a boolean in YAML 1.1',
    source: 'YAML 1.1 bool type' },
  { pattern: /^(?:True|TRUE|False|FALSE)$/, reading: 'a boolean in YAML, but not JSON\'s spelling',
    source: 'YAML 1.1 bool type, YAML 1.2 core schema' },
  { pattern: /^(?:~|Null|NULL)$/, reading: 'null in YAML, but not JSON\'s spelling',
    source: 'YAML 1.1 null type, YAML 1.2 core schema' },
  { pattern: /^[-+]?0b[0-1_]+$/, reading: 'a binary integer in YAML 1.1', source: 'YAML 1.1 int type' },
  { pattern: /^[-+]?0[0-7_]+$/, reading: 'an octal integer in YAML 1.1', source: 'YAML 1.1 int type' },
  { pattern: /^[-+]?(?:0|[1-9][0-9_]*)$/, reading: 'an integer in YAML 1.1', source: 'YAML 1.1 int type' },
  { pattern: /^[-+]?0x[0-9a-fA-F_]+$/, reading: 'a hexadecimal integer in YAML', source: 'YAML 1.1 int type' },
  { pattern: /^[-+]?[1-9][0-9_]*(?::[0-5]?[0-9])+$/, reading: 'a base-60 integer in YAML 1.1',
    source: 'YAML 1.1 int type' },
  { pattern: /^[-+]?(?:[0-9][0-9_]*)?\.[0-9.]*(?:[eE][-+][0-9]+)?$/, reading: 'a float in YAML 1.1',
    source: 'YAML 1.1 float type' },
  { pattern: /^[-+]?[0-9][0-9_]*(?::[0-5]?[0-9])+\.[0-9_]*$/, reading: 'a base-60 float in YAML 1.1',
    source: 'YAML 1.1 float type' },
  { pattern: /^[-+]?\.(?:inf|Inf|INF)$/, reading: 'infinity in YAML', source: 'YAML 1.1 float type, 1.2 core' },
  { pattern: /^\.(?:nan|NaN|NAN)$/, reading: 'not-a-number in YAML', source: 'YAML 1.1 float type, 1.2 core' },
  { pattern: /^[-+]?[0-9]+$/, reading: 'an integer in YAML 1.2', source: 'YAML 1.2 core schema int' },
  { pattern: /^0o[0-7]+$/, reading: 'an octal integer in YAML 1.2', source: 'YAML 1.2 core schema int' },
  { pattern: /^[-+]?(?:\.[0-9]+|[0-9]+(?:\.[0-9]*)?)(?:[eE][-+]?[0-9]+)?$/, reading: 'a float in YAML 1.2',
    source: 'YAML 1.2 core schema float' },
  { pattern: /^[-+]?(?:[0-9][0-9_]*)(?:[eE][-+]?[0-9]+)$/, reading: 'a float in common YAML 1.1 readers',
    source: 'SnakeYAML float resolver' },
  { pattern: /^[-+]?\.[0-9_]+(?:[eE][-+]?[0-9]+)?$/, reading: 'a float in common YAML 1.1 readers',
    source: 'SnakeYAML float resolver' },
  { pattern: /^[-+]?(?:[0-9][0-9_]*)\.[0-9_]*(?:[eE][-+]?[0-9]+)?$/, reading: 'a float in common YAML 1.1 readers',
    source: 'SnakeYAML float resolver' },
  { pattern: /^[-+]?(?:[0-9][0-9_]*)?(?:\.[0-9_]*)?[eE][-+]?[0-9]+$/, reading: 'a float in the yaml library\'s YAML 1.1 schema',
    source: 'yaml library YAML 1.1 schema (looser than the spec)' },
  { pattern: /^[-+]?[0-9][0-9_]*(?::[0-5]?[0-9])+$/, reading: 'a base-60 integer in the yaml library\'s YAML 1.1 schema',
    source: 'yaml library YAML 1.1 schema (looser than the spec)' },
  { pattern: /^[-+]?[0-9][0-9_]*$/, reading: 'an integer in the yaml library\'s YAML 1.1 schema',
    source: 'yaml library YAML 1.1 schema (looser than the spec)' },
  { pattern: /^[0-9]{4}-[0-9]{2}-[0-9]{2}$/, reading: 'a date in YAML 1.1', source: 'YAML 1.1 timestamp type' },
  { pattern: /^[0-9]{4}-[0-9]{1,2}-[0-9]{1,2}(?:[Tt]|[ \t]+)[0-9]{1,2}:[0-9]{2}:[0-9]{2}(?:\.[0-9]*)?(?:[ \t]*(?:Z|[-+][0-9]{1,2}(?::[0-9]{2})?))?$/,
    reading: 'a timestamp in YAML 1.1', source: 'YAML 1.1 timestamp type' },
  { pattern: /^<<$/, reading: 'a merge key in YAML 1.1', source: 'YAML 1.1 merge type' },
  { pattern: /^=$/, reading: 'a value key in YAML 1.1', source: 'YAML 1.1 value type' },
];

/** How the profile reads a plain scalar. */
export function resolvePlain(text: string): Resolution {
  if (text === 'null') {
    return { kind: 'null' };
  }
  if (text === 'true' || text === 'false') {
    return { kind: 'boolean', value: text === 'true' };
  }
  if (INTEGER.test(text) || FRACTION.test(text)) {
    return { kind: 'number', literal: text };
  }
  for (const r of REFUSED) {
    if (r.pattern.test(text)) {
      return { kind: 'refused', reading: r.reading };
    }
  }
  return { kind: 'string' };
}

/** The message for a refused plain scalar: both readings and the fix. */
export function refusal(text: string, reading: string): string {
  const shown = text.length > 40 ? `${text.slice(0, 40)}...` : text;
  const typed = /^(?:y|Y|yes|Yes|YES|on|On|ON|True|TRUE)$/.test(text) ? ', or write true'
    : /^(?:n|N|no|No|NO|off|Off|OFF|False|FALSE)$/.test(text) ? ', or write false'
      : /^(?:~|Null|NULL)$/.test(text) ? ', or write null' : '';
  return `'${shown}' is ${reading} and a string elsewhere; quote it as "${shown}" if it is text${typed}`;
}
