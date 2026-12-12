import { CompileError, type Problem } from '../errors.ts';
import { beyondDouble } from '../json/decimal.ts';
import { NUMBER, JsonNumber, type JsonValue, hasLoneSurrogate, index, member } from '../json/value.ts';
import { writeJson } from '../json/write.ts';
import type { Run } from './handlers.ts';
import { Exact, type Json, Template, type TemplateJson } from './values.ts';

/** The brand by which the CLI recognises a workflow from any copy of the SDK, holding the format version. */
export const WORKFLOW_BRAND = Symbol.for('flowyard.workflow');
/** Version of the definition format this SDK writes (the schema's major version). */
export const FORMAT_VERSION = 1;

/** Retry, timeout and key settings of a task or fan-out; omitted settings are not written (the API's defaults apply). */
export interface Settings {
  readonly maxAttempts?: number;
  readonly backoffMillis?: number;
  readonly maxBackoffMillis?: number;
  readonly timeoutMillis?: number;
  /** Template; placeholders {runId}, {workflow}, {taskKey}, and in a fan-out {index}. */
  readonly idempotencyKey?: string;
}

export interface TaskOptions extends Settings {
  /** Tasks (references or keys) that must succeed first. */
  readonly dependsOn?: readonly (TaskRef | FanOutRef | string)[];
}

export interface FanOutOptions extends Settings {
  /** The ordinary task whose output holds the items. */
  readonly from: TaskRef;
  /** Where the array is in that output: `$` (default) or `$.a.b`. */
  readonly path?: string;
  readonly maxItems?: number;
  /** What each child runs; its input may hold placeholders. */
  readonly run: Run<TemplateJson>;
}

interface Common {
  readonly key: string;
  readonly run: Run<TemplateJson>;
  readonly settings: Settings;
}

/** An ordinary task. */
export interface TaskRef extends Common {
  readonly kind: 'task';
  readonly dependsOn: readonly (TaskRef | FanOutRef | string)[];
}

/** A fan-out template. */
export interface FanOutRef extends Common {
  readonly kind: 'fanOut';
  readonly from: TaskRef;
  readonly path?: string;
  readonly maxItems?: number;
}

/** An ordinary task: `task('fetch', httpCall({url}), {dependsOn: [list], maxAttempts: 5})`. */
export function task<I extends Json>(key: string, run: Run<I>, options: TaskOptions = {}): TaskRef {
  const { dependsOn, ...settings } = options;
  return { kind: 'task', key, run, settings, dependsOn: dependsOn ?? [] };
}

/** A fan-out: one child per item of an array in the output of `from`; `run`'s input may use placeholders. */
export function fanOut(key: string, options: FanOutOptions): FanOutRef {
  const { from, path, maxItems, run, ...settings } = options;
  const ref: FanOutRef = { kind: 'fanOut', key, run, settings, from };
  return { ...ref, ...(path === undefined ? {} : { path }), ...(maxItems === undefined ? {} : { maxItems }) };
}

export interface SchedulingOptions {
  readonly tenant?: string;
  readonly priority?: number;
}

export interface WorkflowOptions {
  readonly name: string;
  /** Every task and fan-out, in definition order (it decides display order and how cycles are reported). */
  readonly tasks: readonly (TaskRef | FanOutRef)[];
  readonly scheduling?: SchedulingOptions;
}

/** A built workflow definition. */
export class Workflow {
  readonly [WORKFLOW_BRAND] = FORMAT_VERSION;
  readonly name: string;
  private readonly value: Map<string, JsonValue>;

  constructor(name: string, value: Map<string, JsonValue>) {
    this.name = name;
    this.value = value;
  }

  /** The definition as the compiler's JSON value (exact numbers). */
  toValue(): Map<string, JsonValue> {
    return this.value;
  }

  /** The definition as JSON text, numbers written exactly. */
  toJsonText(indent = 2): string {
    return writeJson(this.value, indent);
  }

  /** For `JSON.stringify`: the definition as plain values, exact numbers as raw JSON where the runtime allows. */
  toJSON(): unknown {
    return plain(this.value);
  }
}

function plain(value: JsonValue): unknown {
  if (value instanceof JsonNumber) {
    const raw = (JSON as unknown as { rawJSON?: (text: string) => unknown }).rawJSON;
    return raw === undefined ? value.toNumber() : raw(value.literal);
  }
  if (Array.isArray(value)) {
    return value.map(plain);
  }
  if (value instanceof Map) {
    const out: Record<string, unknown> = {};
    for (const [k, v] of value) {
      Object.defineProperty(out, k, { value: plain(v), enumerable: true, writable: true, configurable: true });
    }
    return out;
  }
  return value;
}

/** Whether `value` is a workflow built by any copy of this SDK, and the format version it was built with. */
export function workflowFormat(value: unknown): number | undefined {
  if (typeof value !== 'object' || value === null) {
    return undefined;
  }
  const brand = (value as Record<symbol, unknown>)[WORKFLOW_BRAND];
  return typeof brand === 'number' ? brand : undefined;
}

class Converter {
  readonly problems: Problem[] = [];

  number(n: number, path: string): JsonNumber | undefined {
    if (!Number.isFinite(n)) {
      this.problems.push({ code: 'NON_FINITE_NUMBER', path, message: `${String(n)} is not a JSON number` });
      return undefined;
    }
    if (Number.isInteger(n) && !Number.isSafeInteger(n)) {
      this.problems.push({ code: 'UNSAFE_INTEGER', path, message: `${String(n)} is beyond Number.isSafeInteger, so `
        + "it may not be the number written in the source; use exact('...') for its literal" });
      return undefined;
    }
    return new JsonNumber(String(n));
  }

  value(v: unknown, path: string, inFanOut: boolean): JsonValue | undefined {
    if (v === null || typeof v === 'boolean') {
      return v;
    }
    if (typeof v === 'number') {
      return this.number(v, path);
    }
    if (typeof v === 'string') {
      if (hasLoneSurrogate(v)) {
        this.problems.push({ code: 'INVALID_STRING', path, message: 'the string holds a lone surrogate, which cannot '
          + 'be encoded as UTF-8' });
        return undefined;
      }
      if (inFanOut && v.includes('${')) {
        this.problems.push({ code: 'PLAIN_PLACEHOLDER', path, message: 'a plain string with ${ in a fan-out input; use '
          + "item('a.b'), index(), text`...` for placeholders or literal('...') for the text" });
        return undefined;
      }
      return v;
    }
    if (v instanceof Exact) {
      if (!NUMBER.test(v.literal) || beyondDouble(v.literal)) {
        this.problems.push({ code: 'INVALID_NUMBER', path, message: `exact('${v.literal.slice(0, 40)}') is not a `
          + 'JSON number within the range of a double' });
        return undefined;
      }
      return new JsonNumber(v.literal);
    }
    if (v instanceof Template) {
      if (!inFanOut) {
        this.problems.push({ code: 'PLACEHOLDER_OUTSIDE_FAN_OUT', path, message: 'placeholders are only allowed in a '
          + "fan-out's input" });
        return undefined;
      }
      return v.text;
    }
    if (Array.isArray(v)) {
      const out: JsonValue[] = [];
      (v as unknown[]).forEach((x, i) => {
        if (x === undefined) {
          this.problems.push({ code: 'UNSUPPORTED_VALUE', path: index(path, i), message: 'undefined is not JSON' });
        }
        const converted = x === undefined ? undefined : this.value(x, index(path, i), inFanOut);
        out.push(converted ?? null);
      });
      return out;
    }
    if (typeof v === 'object' && Object.getPrototypeOf(v) === Object.prototype) {
      const out = new Map<string, JsonValue>();
      for (const [k, x] of Object.entries(v as Record<string, unknown>)) {
        if (x === undefined) {
          continue;
        }
        if (hasLoneSurrogate(k)) {
          this.problems.push({ code: 'INVALID_STRING', path, message: 'a key holds a lone surrogate' });
          continue;
        }
        const converted = this.value(x, member(path, k), inFanOut);
        if (converted !== undefined) {
          out.set(k, converted);
        }
      }
      return out;
    }
    this.problems.push({ code: 'UNSUPPORTED_VALUE', path, message: `${typeof v} values are not JSON` });
    return undefined;
  }

  settings(target: Map<string, JsonValue>, settings: Settings, path: string): void {
    for (const name of ['maxAttempts', 'backoffMillis', 'maxBackoffMillis', 'timeoutMillis'] as const) {
      const n = settings[name];
      if (n !== undefined) {
        const converted = this.number(n, member(path, name));
        if (converted !== undefined) {
          target.set(name, converted);
        }
      }
    }
    if (settings.idempotencyKey !== undefined) {
      target.set('idempotencyKey', settings.idempotencyKey);
    }
  }
}

/** Builds a workflow; throws {@link CompileError} with every problem the types cannot catch. */
export function workflow(options: WorkflowOptions): Workflow {
  const c = new Converter();
  const listed = new Set<TaskRef | FanOutRef>(options.tasks);
  const tasks: JsonValue[] = [];
  options.tasks.forEach((t, i) => {
    const path = `tasks[${String(i)}]`;
    const out = new Map<string, JsonValue>([['key', t.key], ['handler', t.run.handler]]);
    const refs: (TaskRef | FanOutRef | string)[] = t.kind === 'task' ? [...t.dependsOn] : [];
    if (t.kind === 'task' && t.dependsOn.length > 0) {
      out.set('dependsOn', t.dependsOn.map((d) => (typeof d === 'string' ? d : d.key)));
    }
    if (t.kind === 'fanOut') {
      refs.push(t.from);
      const spec = new Map<string, JsonValue>([['from', t.from.key]]);
      if (t.path !== undefined) {
        spec.set('path', t.path);
      }
      if (t.maxItems !== undefined) {
        const n = c.number(t.maxItems, `${path}.fanOut.maxItems`);
        if (n !== undefined) {
          spec.set('maxItems', n);
        }
      }
      out.set('fanOut', spec);
    }
    refs.forEach((ref, d) => {
      if (typeof ref !== 'string' && !listed.has(ref)) {
        c.problems.push({ code: 'UNLISTED_TASK', path: t.kind === 'fanOut' ? `${path}.fanOut.from`
          : `${path}.dependsOn[${String(d)}]`, message: `task '${ref.key}' is referenced but not listed in tasks` });
      }
    });
    if (t.run.hasInput) {
      const input = c.value(t.run.input, `${path}.input`, t.kind === 'fanOut');
      if (input !== undefined) {
        out.set('input', input);
      }
    }
    c.settings(out, t.settings, path);
    tasks.push(out);
  });
  const value = new Map<string, JsonValue>([['name', options.name]]);
  if (options.scheduling !== undefined) {
    const s = new Map<string, JsonValue>();
    if (options.scheduling.tenant !== undefined) {
      s.set('tenant', options.scheduling.tenant);
    }
    if (options.scheduling.priority !== undefined) {
      const n = c.number(options.scheduling.priority, 'scheduling.priority');
      if (n !== undefined) {
        s.set('priority', n);
      }
    }
    value.set('scheduling', s);
  }
  value.set('tasks', tasks);
  if (c.problems.length > 0) {
    throw new CompileError(c.problems);
  }
  return new Workflow(options.name, value);
}
