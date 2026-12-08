import type { RunEdge, RunFanOut, RunTask } from '../../api/types';
import { displayStateOf, type DisplayState, type TaskState } from '../../domain/taskState';
import { DISC, edgeKind, type EdgeKind } from './layout';

/** Up to this many children are drawn as ordinary stops; more become one group node. */
export const INLINE_MAX = 8;

/** Collapsed group card, in canvas pixels. */
export const GROUP_W = 212;
export const GROUP_H = 116;
/** Dot matrix of an expanded group: one cell per child, padding and a header row around it. */
export const MATRIX_CELL = 16;
const MATRIX_PAD = 14;
const MATRIX_HEAD = 28;
const MATRIX_GAP = 12;

/** Node id of a fan-out's placeholder or group. No task key can contain a colon. */
export const fanOutNodeId = (key: string): string => `fanout:${key}`;

export type PlaceholderStatus = 'waiting' | 'blocked' | 'empty';

/**
 * Every node carries `slot`: the width its column must keep for it. A fan-out that may grow past
 * INLINE_MAX keeps a group-wide column from the start (placeholder and inline children too), so
 * materialising it never moves another stop sideways. 0 for ordinary stops.
 */
export interface TaskViewNode {
  kind: 'task';
  id: string;
  task: RunTask;
  slot: number;
}

export interface PlaceholderViewNode {
  kind: 'placeholder';
  id: string;
  fanOut: RunFanOut;
  status: PlaceholderStatus;
  slot: number;
}

export interface GroupViewNode {
  kind: 'group';
  id: string;
  fanOut: RunFanOut;
  /** Children in index order. */
  children: RunTask[];
  expanded: boolean;
  slot: number;
}

export type ViewNode = TaskViewNode | PlaceholderViewNode | GroupViewNode;

export interface ViewEdge {
  id: string;
  source: string;
  target: string;
  kind: EdgeKind;
}

export interface GraphView {
  nodes: ViewNode[];
  edges: ViewEdge[];
  /** Node ids of each inline fan-out's children in index order (the layout stacks them so). */
  inline: string[][];
}

export interface GraphInput {
  tasks: readonly RunTask[];
  edges: readonly RunEdge[];
  fanOuts: readonly RunFanOut[];
  /** Fan-out keys whose group the user opened into a dot matrix. */
  expanded: ReadonlySet<string>;
}

/** Matrix columns for n children: roughly 1.25 times wider than tall, 8 to 40 columns. */
export function matrixColumns(n: number): number {
  return Math.min(40, Math.max(8, Math.ceil(Math.sqrt(n * 1.25))));
}

export function nodeSize(node: ViewNode): { width: number; height: number } {
  if (node.kind !== 'group') return { width: DISC, height: DISC };
  if (!node.expanded) return { width: GROUP_W, height: GROUP_H };
  const n = node.children.length;
  const cols = matrixColumns(n);
  const rows = Math.max(1, Math.ceil(n / cols));
  return {
    width: Math.max(GROUP_W, cols * MATRIX_CELL + 2 * MATRIX_PAD),
    height: 2 * MATRIX_PAD + MATRIX_HEAD + MATRIX_GAP + rows * MATRIX_CELL,
  };
}

const BLOCKING: readonly TaskState[] = ['DEAD', 'UPSTREAM_FAILED', 'CANCELLED'];

/** The order a group's own state is picked in: the most urgent state any child is in. */
export const GROUP_URGENCY: readonly DisplayState[] = ['dead', 'retry', 'running', 'ready', 'pending', 'upstream', 'cancelled', 'succeeded'];

export interface GroupSummary {
  state: DisplayState;
  counts: Partial<Record<DisplayState, number>>;
  total: number;
}

export function summarizeChildren(children: readonly RunTask[], now: number): GroupSummary {
  const counts: Partial<Record<DisplayState, number>> = {};
  for (const child of children) {
    const d = displayStateOf(child, now);
    counts[d] = (counts[d] ?? 0) + 1;
  }
  const state = GROUP_URGENCY.find((s) => (counts[s] ?? 0) > 0) ?? 'pending';
  return { state, counts, total: children.length };
}

/** Engine state that stands for a group on its edges: done when all succeeded, active while any runs. */
function groupEdgeState(children: readonly RunTask[]): TaskState {
  if (children.length > 0 && children.every((c) => c.state === 'SUCCEEDED')) return 'SUCCEEDED';
  if (children.some((c) => c.state === 'RUNNING')) return 'RUNNING';
  return 'PENDING';
}

/**
 * Fan-outs of the run, completed from the children when the run detail has no entry for one
 * (an older snapshot): such a fan-out is expanded with as many children as are present.
 */
function fanOutsOf(input: GraphInput, children: Map<string, RunTask[]>): RunFanOut[] {
  const out = [...input.fanOuts];
  const known = new Set(out.map((f) => f.key));
  for (const [key, list] of children) {
    if (known.has(key)) continue;
    const childKeys = new Set(list.map((c) => c.key));
    const from = input.edges.find((e) => childKeys.has(e.child) && !childKeys.has(e.parent))?.parent ?? '';
    const joins = [...new Set(input.edges.filter((e) => childKeys.has(e.parent) && !childKeys.has(e.child)).map((e) => e.child))];
    out.push({
      key,
      from,
      path: '$',
      handler: list[0]?.handler ?? '',
      maxAttempts: list[0]?.maxAttempts ?? 1,
      maxItems: list.length,
      joins,
      expanded: true,
      count: list.length,
    });
  }
  return out;
}

/**
 * What the metro map draws for a run: one stop per ordinary task, and for each fan-out a
 * placeholder (not expanded yet, or expanded with no items), its children as stops (up to
 * INLINE_MAX), or one group node. Structural edges are never drawn. The result depends on the
 * graph's shape and the user's open groups; state changes only change node data and edge kinds.
 */
export function buildGraphView(input: GraphInput): GraphView {
  const children = new Map<string, RunTask[]>();
  for (const task of input.tasks) {
    if (!task.fanOut) continue;
    const list = children.get(task.fanOut.key) ?? [];
    list.push(task);
    children.set(task.fanOut.key, list);
  }
  for (const list of children.values()) list.sort((a, b) => (a.fanOut?.index ?? 0) - (b.fanOut?.index ?? 0));

  const fanOuts = fanOutsOf(input, children);
  const byKey = new Map(input.tasks.map((t) => [t.key, t]));
  /** Task key of a child in a group -> the group's node id. */
  const grouped = new Map<string, string>();
  const representation = new Map<string, ViewNode[]>();
  const inline: string[][] = [];

  for (const f of fanOuts) {
    const list = children.get(f.key) ?? [];
    const id = fanOutNodeId(f.key);
    const slot = Math.max(f.maxItems, f.count ?? 0, list.length) > INLINE_MAX ? GROUP_W : 0;
    if (list.length === 0) {
      const source = byKey.get(f.from);
      const status: PlaceholderStatus = f.expanded ? 'empty' : source && BLOCKING.includes(source.state) ? 'blocked' : 'waiting';
      representation.set(f.key, [{ kind: 'placeholder', id, fanOut: f, status, slot }]);
    } else if (Math.max(list.length, f.count ?? 0) <= INLINE_MAX) {
      representation.set(
        f.key,
        list.map((task) => ({ kind: 'task', id: task.key, task, slot })),
      );
      inline.push(list.map((t) => t.key));
    } else {
      for (const child of list) grouped.set(child.key, id);
      representation.set(f.key, [{ kind: 'group', id, fanOut: f, children: list, expanded: input.expanded.has(f.key), slot }]);
    }
  }

  // Node order: definition order, a fan-out at its first child's place, a placeholder just
  // before its first join (or after its source).
  const nodes: ViewNode[] = [];
  const emitted = new Set<string>();
  const emit = (key: string) => {
    if (emitted.has(key)) return;
    emitted.add(key);
    nodes.push(...(representation.get(key) ?? []));
  };
  const placeholdersBefore = new Map<string, string[]>();
  const placeholdersAfter = new Map<string, string[]>();
  for (const f of fanOuts) {
    if ((children.get(f.key) ?? []).length > 0) continue;
    const join = input.tasks.find((t) => f.joins.includes(t.key));
    const [map, anchor] = join ? [placeholdersBefore, join.key] : [placeholdersAfter, f.from];
    map.set(anchor, [...(map.get(anchor) ?? []), f.key]);
  }
  for (const task of input.tasks) {
    if (task.fanOut) {
      emit(task.fanOut.key);
      continue;
    }
    for (const key of placeholdersBefore.get(task.key) ?? []) emit(key);
    nodes.push({ kind: 'task', id: task.key, task, slot: 0 });
    for (const key of placeholdersAfter.get(task.key) ?? []) emit(key);
  }
  for (const f of fanOuts) emit(f.key);

  // Edge endpoints in node ids, with the state that decides how each is drawn.
  const ids = new Set(nodes.map((n) => n.id));
  const stateOf = new Map<string, TaskState>();
  for (const node of nodes) {
    if (node.kind === 'task') stateOf.set(node.id, node.task.state);
    else if (node.kind === 'group') stateOf.set(node.id, groupEdgeState(node.children));
    else stateOf.set(node.id, node.status === 'empty' ? 'SUCCEEDED' : 'PENDING');
  }
  const edges: ViewEdge[] = [];
  const seen = new Set<string>();
  const add = (source: string, target: string) => {
    if (source === target || !ids.has(source) || !ids.has(target)) return;
    const id = `${source}->${target}`;
    if (seen.has(id)) return;
    seen.add(id);
    edges.push({ id, source, target, kind: edgeKind(stateOf.get(source), stateOf.get(target)) });
  };
  for (const edge of input.edges) {
    if (edge.fanOut) continue;
    add(grouped.get(edge.parent) ?? edge.parent, grouped.get(edge.child) ?? edge.child);
  }
  for (const f of fanOuts) {
    if ((children.get(f.key) ?? []).length > 0) continue;
    const id = fanOutNodeId(f.key);
    add(f.from, id);
    for (const join of f.joins) add(id, join);
  }
  return { nodes, edges, inline };
}

/**
 * The view's shape as a string: node ids and sizes, edges and inline groups, never states. The
 * layout is keyed on it, so a child changing state never runs the layout again.
 */
export function graphShape(view: GraphView): string {
  return JSON.stringify([
    view.nodes.map((n) => {
      const { width, height } = nodeSize(n);
      return [n.id, width, height, n.slot];
    }),
    view.edges.map((e) => [e.source, e.target]),
    view.inline,
  ]);
}

/** The view node a task is drawn in: its own stop, or the group that holds it. */
export function nodeOfTask(view: GraphView, taskKey: string): ViewNode | undefined {
  return view.nodes.find((n) => (n.kind === 'group' ? n.children.some((c) => c.key === taskKey) : n.id === taskKey));
}

export interface FanInProgress {
  /** Children of every fan-out the join waits for, that have succeeded. */
  done: number;
  total: number;
  /** Fan-outs the join depends on that have not expanded yet. */
  waitingFor: string[];
}

/** For each join: how many of the children it waits for are in. Only joins of some fan-out appear. */
export function fanInProgress(tasks: readonly RunTask[], fanOuts: readonly RunFanOut[]): Map<string, FanInProgress> {
  const out = new Map<string, FanInProgress>();
  for (const f of fanOuts) {
    const children = tasks.filter((t) => t.fanOut?.key === f.key);
    const done = children.filter((t) => t.state === 'SUCCEEDED').length;
    for (const join of f.joins) {
      const current = out.get(join) ?? { done: 0, total: 0, waitingFor: [] };
      out.set(join, {
        done: current.done + done,
        total: current.total + children.length,
        waitingFor: f.expanded ? current.waitingFor : [...current.waitingFor, f.key],
      });
    }
  }
  return out;
}
