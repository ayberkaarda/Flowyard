import type { Problem, Violation } from '../../api/types';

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
};

export function headlineFor(problem: Problem | null, violations: Violation[]): string {
  const first = violations[0];
  if (first) return HEADLINES[first.code] ?? 'The definition was rejected.';
  if (problem?.title?.toLowerCase().includes('malformed')) return "This isn't a workflow the API can read.";
  return problem?.title ? `${problem.title}.` : 'The definition was rejected.';
}

/** Every line that should be marked in the editor for these violations. */
export function badLines(text: string, violations: Violation[]): Set<number> {
  const out = new Set<number>();
  for (const v of violations) {
    const cycle = v.code === 'CYCLE' ? parseCycle(v.message) : null;
    if (cycle) for (const n of linesForKeys(text, cycle)) out.add(n);
    const line = lineForPath(text, v.path);
    if (line !== null) out.add(line);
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
