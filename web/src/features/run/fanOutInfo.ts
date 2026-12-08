import type { RunDetail, RunFanOut, RunTask } from '../../api/types';
import { displayStateOf, type DisplayState } from '../../domain/taskState';
import { summarizeChildren } from '../dag/graphView';

/** "$.items" and index 3 -> "$.items[3]"; "$" -> "$[3]". */
export function childItemPath(path: string, index: number): string {
  return `${path || '$'}[${String(index)}]`;
}

export interface FanIn {
  fanOut: RunFanOut;
  /** Children in index order (none before the fan-out expands). */
  children: RunTask[];
}

/** The fan-outs a task joins, with their children. Empty for a task that joins none. */
export function fanInOf(run: RunDetail, taskKey: string): FanIn[] {
  return run.fanOuts
    .filter((f) => f.joins.includes(taskKey))
    .map((fanOut) => ({
      fanOut,
      children: run.tasks.filter((t) => t.fanOut?.key === fanOut.key).sort((a, b) => (a.fanOut?.index ?? 0) - (b.fanOut?.index ?? 0)),
    }));
}

export interface ParentView {
  key: string;
  label: string;
  state: DisplayState;
}

/**
 * What a task depends on, as the inspector lists it: ordinary parents by key, and every fan-out
 * it joins as one entry ("resize ×200") in its most urgent state, never its children one by one.
 * Structural edges stand for the fan-out and are not listed.
 */
export function parentsOf(run: RunDetail, taskKey: string, now: number): ParentView[] {
  const out: ParentView[] = [];
  const byKey = new Map(run.tasks.map((t) => [t.key, t]));
  const joined = new Set<string>();
  for (const edge of run.edges) {
    if (edge.child !== taskKey || edge.fanOut) continue;
    const parent = byKey.get(edge.parent);
    if (!parent) continue;
    if (parent.fanOut) {
      joined.add(parent.fanOut.key);
      continue;
    }
    out.push({ key: parent.key, label: parent.key, state: displayStateOf(parent, now) });
  }
  for (const f of run.fanOuts) if (f.joins.includes(taskKey)) joined.add(f.key);
  for (const key of joined) {
    const children = run.tasks.filter((t) => t.fanOut?.key === key);
    const source = byKey.get(run.fanOuts.find((f) => f.key === key)?.from ?? '');
    const blocked = source && ['DEAD', 'UPSTREAM_FAILED', 'CANCELLED'].includes(source.state);
    out.push({
      key: `fanout:${key}`,
      label: children.length > 0 ? `${key} ×${String(children.length)}` : key,
      state: children.length > 0 ? summarizeChildren(children, now).state : blocked ? 'upstream' : 'pending',
    });
  }
  return out;
}
