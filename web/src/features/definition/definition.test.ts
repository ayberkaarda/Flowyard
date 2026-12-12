import { jsonEqual, readJson } from '@flowyard/sdk/json';
import { emitYaml } from '@flowyard/sdk/yaml';
import { isValidElement } from 'react';
import { describe, expect, it } from 'vitest';
import { SAMPLES } from '../register/samples';
import { definitionFile, storedValue } from './exportDefinition';
import { downloadName, FORMAT_STORAGE_KEY, readFormat, writeFormat } from './format';
import { highlightYamlLine } from './highlight';
import { compileDefinition, convertDefinition, formatDefinitionJson, loadYamlSdk } from './text';

const EXACT = '9007199254740993';
const STORED = `{"name":"etl","tasks":[{"key":"extract","handler":"sleep","dependsOn":[],"input":{"millis":500,"sinceOrderId":${EXACT}},"maxAttempts":3}]}`;

describe('definition format', () => {
  it('is remembered per browser and defaults to JSON', () => {
    localStorage.removeItem(FORMAT_STORAGE_KEY);
    expect(readFormat()).toBe('json');
    writeFormat('yaml');
    expect(localStorage.getItem(FORMAT_STORAGE_KEY)).toBe('yaml');
    expect(readFormat()).toBe('yaml');
    localStorage.setItem(FORMAT_STORAGE_KEY, 'toml');
    expect(readFormat()).toBe('json');
  });

  it('names downloads after the workflow, its version and the format', () => {
    expect(downloadName('etl-nightly', 3, 'json')).toBe('etl-nightly-v3.json');
    expect(downloadName('etl-nightly', 3, 'yaml')).toBe('etl-nightly-v3.flowyard.yaml');
    expect(downloadName('a/b\nc', 1, 'json')).toBe('a_b_c-v1.json');
  });
});

describe('exact text of a definition', () => {
  it('lays JSON out one task per line and keeps every literal', () => {
    const text = formatDefinitionJson(readJson(STORED).value);
    expect(text).toContain(`"sinceOrderId": ${EXACT}`);
    expect(text.split('\n')[0]).toBe('{');
    expect(text).toMatch(/^ {4}\{ "key": "extract", "handler": "sleep"/m);
    expect(jsonEqual(readJson(text).value, readJson(STORED).value)).toBe(true);
  });

  it('reads a stored definition from the API text, not from rounded numbers', () => {
    const rounded = JSON.parse(STORED) as unknown;
    const exact = storedValue(STORED, rounded);
    expect(exact && formatDefinitionJson(exact)).toContain(EXACT);
    // Without the text only the rounded value is left.
    const fallback = storedValue(null, rounded);
    expect(fallback && formatDefinitionJson(fallback)).toContain('9007199254740992');
    expect(storedValue('{ broken', rounded)).toBeNull();
  });

  it('downloads JSON and YAML with the exact literal and the file name', async () => {
    const value = readJson(STORED).value;
    const yaml = await loadYamlSdk();
    const json = definitionFile(value, 'etl', 3, 'json', null);
    expect(json?.fileName).toBe('etl-v3.json');
    expect(json?.type).toBe('application/json');
    expect(json?.text).toContain(`"sinceOrderId": ${EXACT}`);
    const asYaml = definitionFile(value, 'etl', 3, 'yaml', yaml);
    expect(asYaml?.fileName).toBe('etl-v3.flowyard.yaml');
    expect(asYaml?.text.split('\n')[0]).toBe('# etl version 3, stored form (defaults filled in)');
    expect(asYaml?.text).toContain(`sinceOrderId: ${EXACT}`);
    // Both read back to the stored value.
    expect(jsonEqual(yaml.compileYaml(asYaml?.text ?? '').value, value)).toBe(true);
    expect(jsonEqual(readJson(json?.text ?? '').value, value)).toBe(true);
    // A line break in the name stays inside the comment.
    const odd = definitionFile(value, 'etl\nname: injected', 3, 'yaml', yaml);
    expect(odd?.text.split('\n')[0]).toBe('# etl name: injected version 3, stored form (defaults filled in)');
    expect(jsonEqual(yaml.compileYaml(odd?.text ?? '').value, value)).toBe(true);
    // YAML needs the SDK's YAML half.
    expect(definitionFile(value, 'etl', 3, 'yaml', null)).toBeNull();
  });
});

describe('compiling and converting editor text', () => {
  it('sends JSON as typed and YAML as the compact JSON of its value', async () => {
    const json = await compileDefinition(STORED, 'json');
    expect(json.ok && json.json).toBe(STORED);
    const yaml = await compileDefinition(`name: etl\ntasks:\n  - key: a\n    handler: echo\n    input: {id: ${EXACT}}\n`, 'yaml');
    expect(yaml.ok && yaml.json).toBe(`{"name":"etl","tasks":[{"key":"a","handler":"echo","input":{"id":${EXACT}}}]}`);
  });

  it('refuses with positions instead of guessing', async () => {
    const refused = await compileDefinition('name: etl\ntasks:\n  - key: a\n    handler: echo\n    input:\n      on: yes\n', 'yaml');
    expect(refused.ok).toBe(false);
    if (refused.ok) return;
    // `on` as a key is the first refusal on the line; YAML 1.1 reads it as true.
    expect(refused.problems.map((p) => [p.code, p.path, p.line, p.column])).toEqual([['YAML_AMBIGUOUS_SCALAR', 'tasks[0].input.on', 6, 7]]);
    const duplicate = await compileDefinition('{"name":"a","name":"b","tasks":[]}', 'json');
    expect(!duplicate.ok && duplicate.problems[0]?.code).toBe('JSON_DUPLICATE_KEY');
  });

  it('switches a valid definition between JSON and YAML exactly, and refuses an invalid one', async () => {
    const toYaml = await convertDefinition(STORED, 'json', 'yaml');
    expect(toYaml.ok).toBe(true);
    if (!toYaml.ok) return;
    expect(toYaml.text).toContain(`sinceOrderId: ${EXACT}`);
    const back = await convertDefinition(toYaml.text, 'yaml', 'json');
    expect(back.ok && jsonEqual(readJson(back.text).value, readJson(STORED).value)).toBe(true);
    const broken = await convertDefinition('name: x\n  tasks: [', 'yaml', 'json');
    expect(broken.ok).toBe(false);
  });

  it('keeps the sample twins equal', async () => {
    const json = await compileDefinition(SAMPLES.json, 'json');
    const yaml = await compileDefinition(SAMPLES.yaml, 'yaml');
    expect(json.ok && yaml.ok && jsonEqual(json.value, yaml.value)).toBe(true);
  });
});

describe('YAML highlighting', () => {
  const classes = (line: string) =>
    highlightYamlLine(line).map((part) => {
      if (isValidElement<{ className: string; children: string }>(part)) return `${part.props.className}:${part.props.children}`;
      return typeof part === 'string' ? part : 'null';
    });

  it('colours keys, strings, numbers and punctuation of emitted YAML', () => {
    const lines = emitYaml(readJson(STORED).value).split('\n');
    expect(classes(lines[0] ?? '')).toEqual(['k:name', 'p::', ' ', 's:etl']);
    expect(classes('  - key: extract')).toEqual(['  ', 'p:- ', 'k:key', 'p::', ' ', 's:extract']);
    expect(classes(`      sinceOrderId: ${EXACT}`)).toEqual(['      ', 'k:sinceOrderId', 'p::', ' ', `v:${EXACT}`]);
    expect(classes('    dependsOn: []')).toEqual(['    ', 'k:dependsOn', 'p::', ' ', 'p:[]']);
    expect(classes('      "n": "yes"')).toEqual(['      ', 'k:"n"', 'p::', ' ', 's:"yes"']);
    expect(classes('# a comment')).toEqual(['c:# a comment']);
    expect(classes('    input:')).toEqual(['    ', 'k:input', 'p::', 'null']);
  });
});
