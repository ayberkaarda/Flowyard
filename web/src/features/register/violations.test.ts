import { describe, expect, it } from 'vitest';
import { badLines, headlineFor, jsonErrorLine, lineForPath, linesForKeys, parseCycle } from './violations';

const CYCLE = `{
  "name": "cycle-demo",
  "tasks": [
    { "key": "a", "handler": "echo", "dependsOn": ["c"] },
    { "key": "b", "handler": "echo", "dependsOn": ["a"] },
    { "key": "c", "handler": "echo", "dependsOn": ["b"] }
  ]
}`;

describe('register violations', () => {
  it('reads the cycle path from the API message', () => {
    expect(parseCycle('dependency cycle: a -> b -> c -> a')).toEqual(['a', 'b', 'c']);
    expect(parseCycle('unknown handler')).toBeNull();
  });

  it('marks the lines that form the loop', () => {
    expect([...linesForKeys(CYCLE, ['a', 'b', 'c'])]).toEqual([4, 5, 6]);
    const marks = badLines(CYCLE, [{ code: 'CYCLE', path: 'tasks', message: 'dependency cycle: a -> b -> c -> a' }]);
    expect([...marks].sort()).toEqual([4, 5, 6]);
  });

  it('points a task path at its line', () => {
    expect(lineForPath(CYCLE, 'tasks[1].dependsOn[0]')).toBe(5);
    expect(lineForPath(CYCLE, 'name')).toBeNull();
  });

  it('names the problem in plain words', () => {
    expect(headlineFor(null, [{ code: 'CYCLE', path: 'tasks', message: '' }])).toBe('This definition has a cycle.');
    expect(headlineFor({ title: 'Malformed request body' }, [])).toBe("This isn't a workflow the API can read.");
  });

  it('locates a JSON syntax error', () => {
    const text = '{\n  "name": "x",\n  oops\n}';
    let error: unknown;
    try {
      JSON.parse(text);
    } catch (e) {
      error = e;
    }
    expect(jsonErrorLine(text, error)).toBe(3);
  });
});
