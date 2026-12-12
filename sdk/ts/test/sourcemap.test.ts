import { describe, expect, it } from 'vitest';
import { readJson } from '../src/json/read.ts';
import { locate } from '../src/json/source.ts';
import { compileYaml } from '../src/yaml/compile.ts';

const YAML = `name: w
scheduling:
  tenant: t
tasks:
  - key: a
    handler: echo
    input:
      a.b: 1
      a:
        b: 2
      "x[0]": 3
      x: [4]
  - key: b
    handler: echo
`;

describe('source map (test 16)', () => {
  const { source } = compileYaml(YAML);
  const line = (path: string): number | undefined => locate(source, path)?.line;

  it('maps violation paths to the key of the value', () => {
    expect(line('scheduling.tenant')).toBe(3);
    expect(line('tasks')).toBe(4);
    expect(line('tasks[1].handler')).toBe(14);
    expect(line('tasks[1]')).toBe(13);
  });

  it('maps a missing member to its nearest ancestor', () => {
    expect(line('tasks[1].dependsOn')).toBe(13);
    expect(line('tasks[1].dependsOn[0]')).toBe(13);
    expect(line('')).toBe(1);
  });

  it('uses the longest unambiguous prefix when keys contain . or [', () => {
    // tasks[0].input.a.b is the member "a.b" (line 8) or b of a (line 10): ambiguous, so the input's line.
    expect(line('tasks[0].input.a.b')).toBe(7);
    expect(line('tasks[0].input.x[0]')).toBe(7);
    expect(line('tasks[0].input.a')).toBe(9);
  });

  it('works for JSON sources too', () => {
    const json = readJson('{\n "name": "w",\n "tasks": [\n  {"key": "a",\n   "handler": "echo"}]}');
    expect(locate(json.source, 'tasks[0].handler')?.line).toBe(5);
  });
});
