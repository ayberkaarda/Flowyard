import { locate, type JsonValue, type Problem, type SourceNode } from '@flowyard/sdk/json';
import type { Violation } from '../../api/types';
import { parseCycle } from './violations';

/** A place in the editor: 1-based line, and the column when the source gave one. */
export interface Spot {
  line: number;
  column?: number;
}

/** One problem as the page shows it: the API's (or the compiler's) words and where they point. */
export interface Finding {
  code: string;
  path: string;
  message: string;
  spots: Spot[];
  /** Underline the value after a key rather than the key (validator rules judge values; unknown fields are names). */
  preferValue: boolean;
  /** The compiler's own position, worth naming with its column; a looked-up path names only its line. */
  exact: boolean;
}

/** A marked line and the span of it to underline (character offsets; an empty span underlines nothing). */
export interface LineMark {
  line: number;
  start: number;
  end: number;
}

const OPEN = '{[';
const CLOSE = '}]';

function closeQuote(line: string, from: number): number {
  const q = line.charAt(from);
  for (let i = from + 1; i < line.length; i++) {
    const c = line.charAt(i);
    if (q === '"' && c === '\\') i++;
    else if (c === q) {
      if (q === "'" && line.charAt(i + 1) === "'") i++;
      else return i + 1;
    }
  }
  return line.length;
}

/** Whether `i` sits inside a flow collection opened earlier on the line (`[a, b]`, `{ a: 1 }`). */
function inFlow(line: string, i: number): boolean {
  let depth = 0;
  for (let j = 0; j < i; j++) {
    const c = line.charAt(j);
    if (c === '"' || c === "'") j = closeQuote(line, j) - 1;
    else if (OPEN.includes(c)) depth++;
    else if (CLOSE.includes(c)) depth = Math.max(0, depth - 1);
  }
  return depth > 0;
}

/** The span of the token starting at a 1-based column: a quoted string, a bracketed value, an anchor, or a plain scalar. */
export function tokenAt(line: string, column: number): [number, number] {
  const start = Math.min(Math.max(column - 1, 0), line.length);
  const c = line.charAt(start);
  if (c === '' || c === ' ' || c === '\t') return [start, start];
  if (c === '"' || c === "'") return [start, closeQuote(line, start)];
  if (c === '&' || c === '*' || c === '!') {
    const m = /^[^\s,[\]{}]+/.exec(line.slice(start));
    return [start, start + (m?.[0].length ?? 1)];
  }
  let i = start;
  if (OPEN.includes(c)) {
    let depth = 0;
    for (; i < line.length; i++) {
      const ch = line.charAt(i);
      if (ch === '"' || ch === "'") i = closeQuote(line, i) - 1;
      else if (OPEN.includes(ch)) depth++;
      else if (CLOSE.includes(ch) && --depth === 0) {
        i++;
        break;
      }
    }
    // A bracketed start that runs on (`{runId}:{taskKey}`) is one token to the reader.
    while (i < line.length && !/\s/.test(line.charAt(i))) i++;
    return [start, i];
  }
  const flow = inFlow(line, start);
  for (; i < line.length; i++) {
    const ch = line.charAt(i);
    if (flow && (ch === ',' || CLOSE.includes(ch))) break;
    if (ch === ':' && (i + 1 === line.length || /\s/.test(line.charAt(i + 1)))) break;
    if (ch === '#' && i > start && /\s/.test(line.charAt(i - 1))) break;
  }
  return [start, start + line.slice(start, i).trimEnd().length];
}

/** The span to underline for a spot: the token there, or the scalar value after it when it is a key and that is wanted. */
export function underline(line: string, column: number | undefined, preferValue: boolean): [number, number] {
  if (column === undefined) {
    const lead = line.length - line.trimStart().length;
    return [lead, line.length];
  }
  const [start, end] = tokenAt(line, column);
  if (!preferValue || start === end) return [start, end];
  // A whole task or object: the line mark says enough.
  if (OPEN.includes(line.charAt(start))) return [start, start];
  const after = /^\s*:\s*/.exec(line.slice(end));
  if (!after) return [start, end];
  const from = end + after[0].length;
  const next = line.charAt(from);
  if (next === '' || next === '#' || OPEN.includes(next)) return [start, end];
  const value = tokenAt(line, from + 1);
  return value[0] === value[1] ? [start, end] : value;
}

/** Marks for every finding, against the text they were made for. One mark per line (the first finding's span wins). */
export function lineMarks(text: string, findings: readonly Finding[]): LineMark[] {
  const lines = text.split('\n');
  const out = new Map<number, LineMark>();
  for (const f of findings) {
    for (const spot of f.spots) {
      if (out.has(spot.line)) continue;
      const line = (lines[spot.line - 1] ?? '').replace(/\r$/, '');
      const [start, end] = underline(line, spot.column, f.preferValue);
      out.set(spot.line, { line: spot.line, start, end });
    }
  }
  return [...out.values()].sort((a, b) => a.line - b.line);
}

/** Findings for problems the compiler found: positions come from the nodes themselves. */
export function compileFindings(problems: readonly Problem[]): Finding[] {
  return problems.map((p) => {
    const spots: Spot[] = p.line === undefined ? [] : [{ line: p.line, column: p.column ?? 1 }];
    // A duplicate key also names its first occurrence.
    const first = /first at line (\d+)/.exec(p.message)?.[1];
    if (first) spots.push({ line: Number(first) });
    return { code: p.code, path: p.path, message: p.message, spots, preferValue: false, exact: true };
  });
}

function taskIndexes(value: JsonValue, keys: readonly string[]): number[] {
  const tasks = value instanceof Map ? value.get('tasks') : undefined;
  if (!Array.isArray(tasks)) return [];
  const out: number[] = [];
  tasks.forEach((task, i) => {
    const key = task instanceof Map ? task.get('key') : undefined;
    if (typeof key === 'string' && keys.includes(key)) out.push(i);
  });
  return out;
}

/** A position looked up by an API path, through the compiled source's map (the nearest node the path names). */
function spotFor(source: SourceNode, path: string): Spot | null {
  if (path === '') return null;
  const at = locate(source, path);
  return at ? { line: at.line, column: at.column } : null;
}

/**
 * Findings for the API's violations of a compiled source. Each path is looked up in the source map, so YAML and
 * JSON sources are marked on their own lines; a cycle marks every task on the loop.
 */
export function apiFindings(violations: readonly Violation[], value: JsonValue, source: SourceNode): Finding[] {
  return violations.map((v) => {
    const cycle = v.code === 'CYCLE' ? parseCycle(v.message) : null;
    let spots: Spot[];
    if (cycle) {
      spots = taskIndexes(value, cycle)
        .map((i) => spotFor(source, `tasks[${String(i)}]`))
        .filter((s): s is Spot => s !== null);
    } else {
      const spot = v.path === 'tasks' ? null : spotFor(source, v.path);
      spots = spot ? [spot] : [];
    }
    return { code: v.code, path: v.path, message: v.message, spots, preferValue: true, exact: false };
  });
}

/** The path a malformed-body detail starts with (`tasks[1].fanOut.maxitems: unknown field`), or null. */
export function detailPath(detail: string | undefined): string | null {
  const m = /^([^\s:]+): /.exec(detail ?? '');
  return m?.[1] ?? null;
}

/** A malformed-body detail as a finding, marked through its leading path. */
export function detailFinding(detail: string, source: SourceNode): Finding | null {
  const path = detailPath(detail);
  if (path === null) return null;
  const spot = spotFor(source, path);
  return { code: '', path, message: detail, spots: spot ? [spot] : [], preferValue: false, exact: false };
}

const FIELDS: Record<string, readonly string[]> = {
  root: ['name', 'tasks', 'scheduling', '$schema'],
  task: ['key', 'handler', 'dependsOn', 'input', 'maxAttempts', 'idempotencyKey', 'backoffMillis', 'maxBackoffMillis', 'timeoutMillis', 'fanOut'],
  fanOut: ['from', 'path', 'maxItems'],
  scheduling: ['tenant', 'priority'],
};

/** "Field names are case-sensitive: maxItems." when an unknown field differs from a known one only by case. */
export function caseHint(path: string): string | null {
  const m = /(?:^|\.)([^.[\]]+)$/.exec(path);
  const name = m?.[1];
  if (!name) return null;
  const parent = path.slice(0, path.length - name.length).replace(/\.$/, '');
  const scope = parent === '' ? 'root' : /^tasks\[\d+\]$/.test(parent) ? 'task' : /\.fanOut$/.test(parent) ? 'fanOut' : parent === 'scheduling' ? 'scheduling' : null;
  if (!scope) return null;
  const known = FIELDS[scope]?.find((f) => f !== name && f.toLowerCase() === name.toLowerCase());
  return known ? `Field names are case-sensitive: ${known}.` : null;
}

/** "Line 20 needs a look", "Lines 15, 23 need a look", or for a cycle "Lines 4 to 6 form the loop". */
export function marksHint(lines: readonly number[], cycle: boolean): string {
  const sorted = [...lines].sort((a, b) => a - b);
  const first = sorted[0] ?? 0;
  const last = sorted[sorted.length - 1] ?? 0;
  if (cycle) {
    return sorted.length > 1 && last - first === sorted.length - 1 ? `Lines ${first} to ${last} form the loop` : `Lines ${sorted.join(', ')} form the loop`;
  }
  return sorted.length === 1 ? `Line ${first} needs a look` : `Lines ${sorted.join(', ')} need a look`;
}

/** Offset in `text` of a 1-based line and column (clamped to the line). */
export function offsetOf(text: string, line: number, column = 1): number {
  let offset = 0;
  for (let n = 1; n < line; n++) {
    const next = text.indexOf('\n', offset);
    if (next < 0) return text.length;
    offset = next + 1;
  }
  const end = text.indexOf('\n', offset);
  const lineEnd = end < 0 ? text.length : end;
  return Math.min(offset + Math.max(column - 1, 0), lineEnd);
}
