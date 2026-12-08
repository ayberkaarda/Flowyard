import { describe, expect, it } from 'vitest';
import { compactJson, formatDefinition } from './json';

describe('definition formatting', () => {
  it('writes compact JSON with readable spacing', () => {
    expect(compactJson({ a: 1, b: [1, 'x'], c: {} })).toBe('{ "a": 1, "b": [1, "x"], "c": {} }');
  });

  it('puts one task per line and wraps long ones', () => {
    const text = formatDefinition({
      name: 'etl',
      tasks: [
        { key: 'a', handler: 'echo' },
        { key: 'load-warehouse', handler: 'fail.randomly', dependsOn: ['aggregate-daily', 'aggregate-by-region'], idempotencyKey: '{workflow}:{runId}:{taskKey}' },
      ],
    });
    const lines = text.split('\n');
    expect(lines[0]).toBe('{');
    expect(lines[1]).toBe('  "name": "etl",');
    expect(lines[3]).toBe('    { "key": "a", "handler": "echo" },');
    expect(lines.every((l) => l.length <= 80)).toBe(true);
    expect(JSON.parse(text)).toMatchObject({ name: 'etl' });
  });
});
