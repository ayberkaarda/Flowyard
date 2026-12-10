import { describe, expect, it } from 'vitest';
import { rerunBody } from './history';
import { formatJson, rawMember } from './rawJson';

describe('JSON kept as text', () => {
  const run = '{"id":"r","params":{"n":9007199254740993,"f":1.10,"s":"a}\\"b","deep":{"x":[1e400,-0.0]}},"state":"FAILED"}';

  it('takes a member exactly as written', () => {
    expect(rawMember(run, 'params')).toBe('{"n":9007199254740993,"f":1.10,"s":"a}\\"b","deep":{"x":[1e400,-0.0]}}');
    expect(rawMember(run, 'state')).toBe('"FAILED"');
    expect(rawMember(run, 'missing')).toBeNull();
    expect(rawMember('[1]', 'params')).toBeNull();
  });

  it('indents without touching literals', () => {
    const text = formatJson(rawMember(run, 'params') ?? '');
    expect(text).toContain('"n": 9007199254740993');
    expect(text).toContain('"f": 1.10');
    expect(text).toContain('1e400');
    expect(text).toContain('"s": "a}\\"b"');
    expect(formatJson('{}')).toBe('{}');
  });

  it('sends params verbatim in the re-run body', () => {
    expect(rerunBody({ fromTask: 'collect' })).toBe('{"fromTask":"collect"}');
    expect(rerunBody({ fromTask: 'res"ize', paramsText: ' {"n": 9007199254740993} ' })).toBe('{"fromTask":"res\\"ize","params":{"n": 9007199254740993}}');
  });
});
