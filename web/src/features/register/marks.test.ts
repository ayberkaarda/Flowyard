import { readJson } from '@flowyard/sdk/json';
import { compileYaml } from '@flowyard/sdk/yaml';
import { describe, expect, it } from 'vitest';
import { apiFindings, caseHint, compileFindings, detailFinding, detailPath, lineMarks, marksHint, offsetOf, tokenAt, underline } from './marks';
import { compileHeadline, readings } from './wording';

const YAML = `name: fanout-thumbnails
tasks:
  - key: list
    handler: echo
    input:
      items:
        - { name: harbour.png, millis: 900 }
  - key: resize
    handler: thumbnail
    fanOut: { from: list, path: $.items, maxItems: 50 }
    input:
      millis: \${item.millis}
  - key: collect
    handler: collect
    dependsOn: [resise]
`;

describe('tokens to underline', () => {
  it('takes the word, quoted string, anchor or bracketed value at a column', () => {
    expect(tokenAt('    handler: thumbnail', 5)).toEqual([4, 11]);
    expect(tokenAt('    handler: thumbnail', 14)).toEqual([13, 22]);
    expect(tokenAt('    dependsOn: [resise, b]', 17)).toEqual([16, 22]);
    expect(tokenAt('    "handler": "thumb nail",', 16)).toEqual([15, 27]);
    expect(tokenAt('    input: &notify { channel: ops }', 12)).toEqual([11, 18]);
    expect(tokenAt('    idempotencyKey: {runId}:{taskKey}', 21)).toEqual([20, 37]);
    expect(tokenAt('      message: done # why', 16)).toEqual([15, 19]);
    expect(tokenAt('x', 9)).toEqual([1, 1]);
  });

  it('underlines the value after a key when the rule judged the value', () => {
    expect(underline('    handler: thumbnail', 5, true)).toEqual([13, 22]);
    expect(underline('    handler: thumbnail', 5, false)).toEqual([4, 11]);
    expect(underline('    "handler": "x"', 5, true)).toEqual([15, 18]);
    // A key holding a block or a flow object keeps the key; a whole object is not underlined.
    expect(underline('    input:', 5, true)).toEqual([4, 9]);
    expect(underline('    { "key": "a" },', 5, true)).toEqual([4, 4]);
  });
});

describe('marks on YAML lines', () => {
  const { value, source } = compileYaml(YAML);

  it('marks API violations on the YAML lines through the source map', () => {
    const findings = apiFindings(
      [
        { code: 'UNKNOWN_HANDLER', path: 'tasks[1].handler', message: "unknown handler 'thumbnail'" },
        { code: 'MISSING_DEPENDENCY', path: 'tasks[2].dependsOn[0]', message: "task 'collect' depends on unknown task 'resise'" },
      ],
      value,
      source,
    );
    expect(findings.map((f) => f.spots.map((s) => s.line))).toEqual([[9], [15]]);
    const marks = lineMarks(YAML, findings);
    expect(marks).toEqual([
      { line: 9, start: 13, end: 22 },
      { line: 15, start: 16, end: 22 },
    ]);
    expect(marksHint(marks.map((m) => m.line), false)).toBe('Lines 9, 15 need a look');
  });

  it('marks every task on a cycle and a path with no node at its nearest ancestor', () => {
    const cycle = apiFindings([{ code: 'CYCLE', path: 'tasks', message: 'dependency cycle: list -> resize -> list' }], value, source);
    expect(cycle[0]?.spots.map((s) => s.line)).toEqual([3, 8]);
    const missing = apiFindings([{ code: 'INVALID_FIELD', path: 'tasks[2].fanOut.from', message: 'x' }], value, source);
    expect(missing[0]?.spots.map((s) => s.line)).toEqual([13]);
    expect(marksHint([3, 4, 5], true)).toBe('Lines 3 to 5 form the loop');
  });

  it('marks a malformed-body detail through its leading path', () => {
    expect(detailPath('tasks[1].fanOut.maxitems: unknown field')).toBe('tasks[1].fanOut.maxitems');
    expect(detailPath('body is not valid JSON')).toBeNull();
    const found = detailFinding('tasks[1].handler: duplicate field', source);
    expect(found?.spots).toEqual([{ line: 9, column: 5 }]);
    expect(caseHint('tasks[1].fanOut.maxitems')).toBe('Field names are case-sensitive: maxItems.');
    expect(caseHint('tasks[0].DependsOn')).toBe('Field names are case-sensitive: dependsOn.');
    expect(caseHint('tasks[0].nonsense')).toBeNull();
  });

  it('marks compile errors at their own line and column', () => {
    let problems: readonly { code: string; path: string; message: string; line?: number; column?: number }[] = [];
    try {
      compileYaml(YAML.replace('      millis: ${item.millis}', '      millis: ${item.millis}\n      overwrite: yes'));
    } catch (error) {
      problems = (error as { problems: typeof problems }).problems;
    }
    const findings = compileFindings(problems);
    expect(findings).toHaveLength(1);
    expect(findings[0]?.spots).toEqual([{ line: 13, column: 18 }]);
    expect(findings[0]?.exact).toBe(true);
    expect(compileHeadline(findings, 'yaml')).toBe('“yes” reads two ways.');
    const reads = findings[0] && readings(findings[0]);
    expect(reads?.shown).toBe('overwrite: yes');
    expect(reads?.rows).toEqual([
      { reader: 'YAML 1.1', reads: 'true' },
      { reader: 'YAML 1.2', reads: '"yes"' },
    ]);
    expect(reads?.instead).toEqual(['overwrite: "yes"', 'overwrite: true']);
  });

  it('marks JSON the same way', () => {
    const json = '{\n  "name": "x",\n  "tasks": [\n    { "key": "a", "handler": "nope" }\n  ]\n}';
    const parsed = readJson(json);
    const findings = apiFindings([{ code: 'UNKNOWN_HANDLER', path: 'tasks[0].handler', message: 'x' }], parsed.value, parsed.source);
    expect(lineMarks(json, findings)).toEqual([{ line: 4, start: 29, end: 35 }]);
  });

  it('finds the offset of a line and column for the caret', () => {
    expect(offsetOf('ab\ncde\nf', 2, 2)).toBe(4);
    expect(offsetOf('ab\ncde\nf', 2, 99)).toBe(6);
    expect(offsetOf('ab', 5)).toBe(2);
  });
});
