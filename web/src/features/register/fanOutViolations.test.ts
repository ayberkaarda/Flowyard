import { describe, expect, it } from 'vitest';
import { fanOutTemplates } from '../workflows/fanOuts';
import { badLines, fanOutHint, fieldLineForPath, headlineFor } from './violations';

const FAN = `{
  "name": "thumbnails",
  "tasks": [
    { "key": "list", "handler": "echo" },
    {
      "key": "resize",
      "handler": "sleep",
      "fanOut": { "from": "list", "path": "$.items[0]" },
      "input": { "millis": "\${item.millis}" }
    },
    { "key": "collect", "handler": "collect", "dependsOn": ["resize"] }
  ]
}`;

describe('fan-out violations', () => {
  it('has a headline for a nested fan-out', () => {
    expect(headlineFor(null, [{ code: 'NESTED_FAN_OUT', path: 'tasks[2].fanOut.from', message: 'x' }])).toBe('A fan-out reads from another fan-out.');
  });

  it('explains each fan-out rule in plain words, and nothing for other violations', () => {
    expect(fanOutHint({ code: 'NESTED_FAN_OUT', path: 'tasks[2].fanOut.from', message: '' })).toMatch(/ordinary task/);
    expect(fanOutHint({ code: 'INVALID_FIELD', path: 'tasks[1].fanOut.path', message: 'bad path' })).toMatch(/no wildcards/);
    expect(fanOutHint({ code: 'INVALID_FIELD', path: 'tasks[1].fanOut.maxItems', message: '' })).toMatch(/maxItems runs from 1/);
    expect(fanOutHint({ code: 'MISSING_DEPENDENCY', path: 'tasks[1].fanOut.from', message: '' })).toMatch(/not in this workflow/);
    expect(fanOutHint({ code: 'INVALID_FIELD', path: 'tasks[1].dependsOn', message: 'a fan-out task cannot have dependsOn' })).toMatch(/only parent/);
    expect(fanOutHint({ code: 'INVALID_FIELD', path: 'tasks[1].input.millis', message: 'unknown placeholder in fan-out input' })).toMatch(/\$\{index\}/);
    expect(fanOutHint({ code: 'LIMIT_EXCEEDED', path: 'tasks[1].fanOut.maxItems', message: '' })).toMatch(/Lower fanOut.maxItems/);
    expect(fanOutHint({ code: 'UNKNOWN_HANDLER', path: 'tasks[0].handler', message: 'unknown handler' })).toBeNull();
  });

  it('marks the task and the fanOut line it points at', () => {
    expect(fieldLineForPath(FAN, 'tasks[1].fanOut.path')).toBe(8);
    expect(fieldLineForPath(FAN, 'tasks[1].input')).toBe(9);
    expect(fieldLineForPath(FAN, 'tasks[0].key')).toBeNull();
    expect([...badLines(FAN, [{ code: 'INVALID_FIELD', path: 'tasks[1].fanOut.path', message: '' }])].sort()).toEqual([6, 8]);
  });
});

describe('fan-out templates of a definition', () => {
  it('lists each template with its source, path, limit and joins', () => {
    const templates = fanOutTemplates(JSON.parse(FAN.replace('$.items[0]', '$.items')) as Parameters<typeof fanOutTemplates>[0]);
    expect(templates).toEqual([
      { key: 'resize', from: 'list', path: '$.items', maxItems: null, handler: 'sleep', maxAttempts: null, input: { millis: '${item.millis}' }, joins: ['collect'] },
    ]);
  });
});
