import { describe, expect, it } from 'vitest';
import { CompileError, collect, echo, exact, fanOut, handler, index, item, literal, sleep, task, text, workflow,
  workflowFormat, WORKFLOW_BRAND } from '../src/index.ts';
import { writeJson } from '../src/json/write.ts';

function problems(run: () => unknown): { code: string; path: string }[] {
  try {
    run();
  } catch (e) {
    if (e instanceof CompileError) {
      return e.problems.map((p) => ({ code: p.code, path: p.path }));
    }
    throw e;
  }
  return [];
}

describe('builder (test 15)', () => {
  it('writes exactly what was given, in order, without defaults or nulls', () => {
    const a = task('a', echo({ n: 1 }));
    const f = fanOut('f', { from: a, run: sleep({ millis: item('ms'), file: text`x/${index()}-${item('n')} $\{y}` }) });
    const j = task('j', collect(), { dependsOn: [f, 'a'], maxAttempts: 5, idempotencyKey: '{runId}:{taskKey}' });
    const wf = workflow({ name: 'w', tasks: [j, a, f], scheduling: { tenant: 't' } });
    expect(wf.toJsonText(0)).toBe('{"name":"w","scheduling":{"tenant":"t"},"tasks":['
      + '{"key":"j","handler":"collect","dependsOn":["f","a"],"maxAttempts":5,"idempotencyKey":"{runId}:{taskKey}"},'
      + '{"key":"a","handler":"echo","input":{"n":1}},'
      + '{"key":"f","handler":"sleep","fanOut":{"from":"a"},"input":{"millis":"${item.ms}","file":"x/${index}-${item.n} $${y}"}}]}\n'
        .replace('\n', ''));
    expect(wf.toJsonText(0)).not.toContain('null');
  });

  it('writes exact literals and refuses numbers JavaScript cannot represent', () => {
    expect(workflow({ name: 'w', tasks: [task('a', echo({ big: exact('9007199254740993') }))] }).toJsonText(0))
      .toContain('"big":9007199254740993');
    expect(problems(() => workflow({ name: 'w', tasks: [task('a', echo({ n: 2 ** 53 + 2, i: Infinity,
      s: '\ud800', e: exact('1.0e+400') }))] }))).toEqual([
      { code: 'UNSAFE_INTEGER', path: 'tasks[0].input.n' },
      { code: 'NON_FINITE_NUMBER', path: 'tasks[0].input.i' },
      { code: 'INVALID_STRING', path: 'tasks[0].input.s' },
      { code: 'INVALID_NUMBER', path: 'tasks[0].input.e' },
    ]);
  });

  it('refuses unlisted references, plain ${ in a fan-out and placeholders outside one', () => {
    const a = task('a', echo(null));
    const ghost = task('ghost', echo(null));
    const f = fanOut('f', { from: ghost, run: echo({ s: '${item.x}', ok: literal('${item.x}') }) });
    const b = task('b', echo(null), { dependsOn: [ghost] });
    // Types bypassed: a placeholder in an ordinary task.
    const c = task('c', echo({ p: item() }) as unknown as ReturnType<typeof echo<null>>);
    expect(problems(() => workflow({ name: 'w', tasks: [a, f, b, c] }))).toEqual([
      { code: 'UNLISTED_TASK', path: 'tasks[1].fanOut.from' },
      { code: 'PLAIN_PLACEHOLDER', path: 'tasks[1].input.s' },
      { code: 'UNLISTED_TASK', path: 'tasks[2].dependsOn[0]' },
      { code: 'PLACEHOLDER_OUTSIDE_FAN_OUT', path: 'tasks[3].input.p' },
    ]);
  });

  it('escapes ${ in text templates and literal()', () => {
    const a = task('a', echo(null));
    const f = fanOut('f', { from: a, run: handler('custom', { t: text`a$\{b}`, l: literal('$${c} ${d}') }) });
    const json = workflow({ name: 'w', tasks: [a, f] }).toJsonText(0);
    expect(json).toContain('"t":"a$${b}"');
    expect(json).toContain('"l":"$$${c} $${d}"');
  });

  it('is recognised by its brand from any copy of the SDK', () => {
    const wf = workflow({ name: 'w', tasks: [task('a', echo(null))] });
    expect(workflowFormat(wf)).toBe(1);
    const foreign = { [Symbol.for('flowyard.workflow')]: 2, toValue: () => new Map() };
    expect(workflowFormat(foreign)).toBe(2);
    expect(workflowFormat({})).toBeUndefined();
    expect(wf[WORKFLOW_BRAND]).toBe(1);
  });

  it('serialises through JSON.stringify with exact numbers', () => {
    const wf = workflow({ name: 'w', tasks: [task('a', echo({ big: exact('9007199254740993') }))] });
    expect(JSON.stringify(wf)).toContain('9007199254740993');
    expect(writeJson(wf.toValue(), 0)).toBe(JSON.stringify(wf));
  });
});
