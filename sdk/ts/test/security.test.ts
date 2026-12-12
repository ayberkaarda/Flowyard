import { describe, expect, it } from 'vitest';
import { CompileError } from '../src/errors.ts';
import { readJson } from '../src/json/read.ts';
import { compileYaml } from '../src/yaml/compile.ts';

function code(run: () => unknown): string {
  const started = performance.now();
  try {
    run();
    return 'OK';
  } catch (e) {
    if (e instanceof CompileError) {
      return e.problems[0]!.code;
    }
    throw e;
  } finally {
    expect(performance.now() - started).toBeLessThan(2000);
  }
}

const MIB = 1024 * 1024;

/** Hostile inputs end in their error within 2 s, with no uncaught exception (test 13). */
describe('hostile inputs', () => {
  it('refuses a billion-laughs document at the first anchor', () => {
    const lines = ['a: &a ["lol","lol","lol","lol","lol","lol","lol","lol","lol"]'];
    for (let i = 1; i < 10; i++) {
      const prev = String.fromCharCode(96 + i);
      const next = String.fromCharCode(97 + i);
      lines.push(`${next}: &${next} [${Array(9).fill(`*${prev}`).join(',')}]`);
    }
    expect(code(() => compileYaml(`${lines.join('\n')}\n`))).toBe('YAML_ALIAS');
  });

  it('refuses deep flow nesting without a stack overflow', () => {
    expect(['TOO_DEEP', 'YAML_SYNTAX', 'TOO_LARGE']).toContain(code(() => compileYaml(`v: ${'['.repeat(MIB - 4)}`)));
    expect(['TOO_DEEP', 'YAML_SYNTAX', 'TOO_LARGE']).toContain(code(() => compileYaml(`v: ${'{a: '.repeat(MIB / 4 - 4)}`)));
    expect(['TOO_DEEP', 'JSON_SYNTAX']).toContain(code(() => readJson('['.repeat(MIB - 1))));
  });

  it('cannot be made to skip the depth check by a quote in a plain scalar (review finding 1)', () => {
    for (const lead of ["a: don't\n", 'a: say "hi\n']) {
      expect(code(() => compileYaml(`${lead}v: ${'['.repeat(MIB - 20)}`))).toBe('TOO_DEEP');
      expect(code(() => compileYaml(`${lead}v: ${'{a: '.repeat(MIB / 4 - 10)}`))).toBe('TOO_DEEP');
    }
  });

  it('refuses block sequences nested on one line', () => {
    expect(code(() => compileYaml(`v: ${'- '.repeat(MIB / 2 - 10)}x\n`))).toBe('TOO_DEEP');
    expect(code(() => compileYaml(`v:\n  ${'- '.repeat(60)}x\n`))).toBe('OK');
  });

  it('refuses deep block nesting', () => {
    let text = '';
    for (let i = 0; i < 100; i++) {
      text += `${' '.repeat(i)}k:\n`;
    }
    text += `${' '.repeat(100)}v\n`;
    expect(code(() => compileYaml(text))).toBe('TOO_DEEP');
  });

  it('accepts 64 levels and refuses 65', () => {
    expect(code(() => compileYaml(`v: ${'['.repeat(63)}${']'.repeat(63)}\n`))).toBe('OK');
    expect(code(() => compileYaml(`v: ${'['.repeat(64)}${']'.repeat(64)}\n`))).toBe('TOO_DEEP');
    expect(code(() => readJson(`{"v": ${'['.repeat(63)}${']'.repeat(63)}}`))).toBe('OK');
    expect(code(() => readJson(`{"v": ${'['.repeat(64)}${']'.repeat(64)}}`))).toBe('TOO_DEEP');
  });


  it('refuses over-long numbers, over-size sources and UTF-16', () => {
    expect(code(() => compileYaml(`v: ${'1'.repeat(1001)}\n`))).toBe('NUMBER_TOO_LONG');
    expect(code(() => compileYaml(`v: "${'a'.repeat(MIB)}"\n`))).toBe('TOO_LARGE');
    expect(code(() => compileYaml(new Uint8Array(MIB + 1).fill(0x61)))).toBe('TOO_LARGE');
    const ascii = 'v: 1\n';
    const units = Array.from({ length: ascii.length }, (_, i) => [ascii.charCodeAt(i), 0]).flat();
    const utf16 = new Uint8Array([0xff, 0xfe, ...units]);
    expect(code(() => compileYaml(utf16))).toBe('INVALID_ENCODING');
    const noBom = new Uint8Array(units);
    expect(code(() => compileYaml(noBom))).toBe('INVALID_ENCODING');
  });
});

/**
 * A large valid document is accepted within its own bound: accepting legal input is not held to the 2 s budget of
 * refusals, which hostile input must meet (ADR 0011, deviation 34).
 */
describe('large valid input', () => {
  it('accepts a 100,000-key mapping within 6 s', () => {
    const members = Array.from({ length: 100_000 }, (_, i) => `k${i.toString(36)}: 1`);
    const started = performance.now();
    expect(compileYaml(`name: x\ninput: {${members.join(',')}}\n`).value).toBeInstanceOf(Map);
    expect(performance.now() - started).toBeLessThan(6000);
  });
});
