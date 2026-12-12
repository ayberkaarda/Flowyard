import type { Problem, Violation } from '../../api/types';
import { problemsHeadline } from './wording';

/** "dependency cycle: a -> b -> c -> a" → ["a", "b", "c"]; null when it is not a cycle message. */
export function parseCycle(message: string): string[] | null {
  const match = /cycle:\s*(.+)$/i.exec(message);
  if (!match?.[1]) return null;
  const keys = match[1].split('->').map((k) => k.trim()).filter(Boolean);
  if (keys.length < 2) return null;
  if (keys[0] === keys[keys.length - 1]) keys.pop();
  return keys;
}

const escapeRe = (s: string) => s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');

/** 1-based line numbers whose task declares one of `keys`. */
export function linesForKeys(text: string, keys: readonly string[]): Set<number> {
  const out = new Set<number>();
  const lines = text.split('\n');
  for (const key of keys) {
    const re = new RegExp(`"key"\\s*:\\s*"${escapeRe(key)}"`);
    lines.forEach((line, i) => {
      if (re.test(line)) out.add(i + 1);
    });
  }
  return out;
}

/** Line of the task a violation path points at (tasks[2].dependsOn[0] → the third "key"). */
export function lineForPath(text: string, path: string): number | null {
  const match = /^tasks\[(\d+)\]/.exec(path);
  if (!match?.[1]) return null;
  const wanted = Number(match[1]);
  let seen = -1;
  const lines = text.split('\n');
  for (let i = 0; i < lines.length; i++) {
    if (/"key"\s*:/.test(lines[i] ?? '')) {
      seen++;
      if (seen === wanted) return i + 1;
    }
  }
  return null;
}

const HEADLINES: Record<string, string> = {
  CYCLE: 'This definition has a cycle.',
  MISSING_DEPENDENCY: 'A dependency points nowhere.',
  SELF_DEPENDENCY: 'A task depends on itself.',
  DUPLICATE_KEY: 'Two tasks share a key.',
  UNKNOWN_HANDLER: "A handler isn't known.",
  EMPTY_WORKFLOW: 'The workflow has no tasks.',
  LIMIT_EXCEEDED: 'The workflow is over a limit.',
  INVALID_FIELD: 'A field is not valid.',
  NESTED_FAN_OUT: 'A fan-out reads from another fan-out.',
};

const isFanOutViolation = (v: Violation) => v.code === 'NESTED_FAN_OUT' || /\.fanOut\b/.test(v.path) || /fan-?out/i.test(v.message);

/**
 * Plain advice for violations of a fan-out block, shown under the API's own message. Null for
 * anything else: those messages already say what to change.
 */
export function fanOutHint(v: Violation): string | null {
  if (!isFanOutViolation(v)) return null;
  if (v.code === 'NESTED_FAN_OUT') {
    return 'A fan-out can only read the output of an ordinary task. Point fanOut.from at a task without a fanOut block.';
  }
  if (v.code === 'MISSING_DEPENDENCY') return 'fanOut.from names a task that is not in this workflow.';
  if (v.code === 'SELF_DEPENDENCY') return 'A fan-out cannot read its own output: fanOut.from must name another task.';
  if (v.code === 'CYCLE') return 'A fan-out depends on its fanOut.from task, so that task cannot wait for the fan-out or its joins.';
  if (v.code === 'LIMIT_EXCEEDED') {
    return 'Each fan-out counts as maxItems tasks (and edges to each join) when the limits are checked. Lower fanOut.maxItems.';
  }
  if (/\.fanOut\.path/.test(v.path)) {
    return 'Use $ for the whole output, or $.a.b to step into it: up to 8 names of letters, digits, _ or -, with no wildcards, filters or indexes.';
  }
  if (/\.fanOut\.maxItems/.test(v.path)) return "maxItems runs from 1 to the server's fan-out limit (1,000 unless the operator changed it).";
  if (/\.fanOut\.from/.test(v.path)) return 'fanOut.from is the key of the task whose output holds the items.';
  if (/\.dependsOn/.test(v.path)) {
    return "A fan-out's only parent is its fanOut.from task. Move the other dependencies onto that task instead.";
  }
  if (/\.input/.test(v.path)) {
    return 'In a fan-out input only ${item}, ${item.a.b} and ${index} are replaced. Write $${ for a literal ${.';
  }
  if (/\.idempotencyKey/.test(v.path)) return '{index} only works in the idempotencyKey of a fan-out task.';
  return 'Check the fanOut block: from (required), path and maxItems.';
}

export function headlineFor(problem: Problem | null, violations: Violation[], status?: number): string {
  if (status === 415) return 'The API only takes JSON.';
  const first = violations[0];
  // Different problems at once: count them rather than name only the first.
  if (new Set(violations.map((v) => v.code)).size > 1) return problemsHeadline(violations.length);
  if (first) return HEADLINES[first.code] ?? 'The definition was rejected.';
  if (problem?.title?.toLowerCase().includes('malformed')) return "This isn't a workflow the API can read.";
  return problem?.title ? `${problem.title}.` : 'The definition was rejected.';
}

/**
 * Line of a named field inside the task a path points at (tasks[1].fanOut.from → the line with
 * "fanOut" in the second task, or "from" when it is on its own line). Null when not found.
 */
export function fieldLineForPath(text: string, path: string): number | null {
  const match = /^tasks\[\d+\]\.(\w+)(?:\.(\w+))?/.exec(path);
  const field = match?.[1];
  if (!field || field === 'key') return null;
  const start = lineForPath(text, path);
  if (start === null) return null;
  const lines = text.split('\n');
  const taskStart = start - 1;
  // The task's own lines: from its "key" to the next task's "key".
  let end = lines.length;
  for (let i = taskStart + 1; i < lines.length; i++) {
    if (/"key"\s*:/.test(lines[i] ?? '')) {
      end = i;
      break;
    }
  }
  const find = (name: string, from: number) => {
    const re = new RegExp(`"${escapeRe(name)}"\\s*:`);
    for (let i = from; i < end; i++) if (re.test(lines[i] ?? '')) return i;
    return -1;
  };
  const fieldAt = find(field, taskStart);
  if (fieldAt < 0) return null;
  const sub = match[2] ? find(match[2], fieldAt) : -1;
  return (sub >= 0 ? sub : fieldAt) + 1;
}

/** Every line that should be marked in the editor for these violations. */
export function badLines(text: string, violations: Violation[]): Set<number> {
  const out = new Set<number>();
  for (const v of violations) {
    const cycle = v.code === 'CYCLE' ? parseCycle(v.message) : null;
    if (cycle) for (const n of linesForKeys(text, cycle)) out.add(n);
    const line = lineForPath(text, v.path);
    if (line !== null) out.add(line);
    if (isFanOutViolation(v)) {
      const field = fieldLineForPath(text, v.path);
      if (field !== null) out.add(field);
    }
  }
  return out;
}

/** Locates a JSON.parse failure ("… at position 42") as a 1-based line number. */
export function jsonErrorLine(text: string, error: unknown): number | null {
  const message = error instanceof Error ? error.message : '';
  const pos = /position (\d+)/.exec(message);
  if (pos?.[1]) return text.slice(0, Number(pos[1])).split('\n').length;
  const line = /line (\d+)/.exec(message);
  return line?.[1] ? Number(line[1]) : null;
}
