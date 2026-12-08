import type { EdgeLabel, GraphLabel, NodeLabel } from '@dagrejs/dagre';
import dagre from '@dagrejs/dagre';
import type { TaskState } from '../../domain/taskState';

/** Metro-map geometry from the design: discs on a 145 x 124 grid, labels hanging below. */
export const DISC = 46;
export const DISC_SELECTED = 60;
export const COLUMN_STEP = 145;
export const ROW_STEP = 124;
export const LABEL_WIDTH = 136;
/** Room left of the first disc centre and above the first row, so labels and halos fit. */
export const PAD_X = LABEL_WIDTH / 2;
export const PAD_TOP = DISC / 2;
/** Room below the lowest disc centre for a two-line label. */
export const PAD_BOTTOM = 78;

const LAYOUT_ROOT = '__layout_root__';
/** Room between a wide node (group card, dot matrix) and the next column. */
const WIDE_GAP = 80;
/** Room under a node that carries its own label inside (group card). */
const PAD_BOTTOM_BOX = 16;
/** Room above a box node for its selection ring. */
const BOX_RING = 8;
/** Vertical room between two nodes in one column, edge to edge. */
const ROW_GAP = ROW_STEP - DISC;

export interface Point {
  x: number;
  y: number;
}

export interface MetroLayout {
  /** Node centres by id (task key or fan-out node id), in canvas pixels. */
  centers: Map<string, Point>;
  /** Column of every node: the longest path from a root. */
  ranks: Map<string, number>;
  width: number;
  height: number;
}

export interface LayoutNode {
  id: string;
  width: number;
  height: number;
  /** Width the node's column keeps even when the node itself is narrower (a fan-out's reserve). */
  slot?: number;
}

export interface LayoutEdge {
  source: string;
  target: string;
}

/** Longest path from any root, so a node's column depends only on what comes before it. */
function longestPathRanks(ids: readonly string[], edges: readonly LayoutEdge[]): Map<string, number> {
  const parents = new Map<string, string[]>(ids.map((id) => [id, []]));
  const children = new Map<string, string[]>(ids.map((id) => [id, []]));
  for (const e of edges) {
    parents.get(e.target)?.push(e.source);
    children.get(e.source)?.push(e.target);
  }
  const rank = new Map<string, number>();
  const waiting = new Map(ids.map((id) => [id, parents.get(id)?.length ?? 0]));
  const queue = ids.filter((id) => waiting.get(id) === 0);
  for (const id of queue) rank.set(id, 0);
  for (let i = 0; i < queue.length; i++) {
    const id = queue[i] ?? '';
    const r = rank.get(id) ?? 0;
    for (const child of children.get(id) ?? []) {
      rank.set(child, Math.max(rank.get(child) ?? 0, r + 1));
      const left = (waiting.get(child) ?? 0) - 1;
      waiting.set(child, left);
      if (left === 0) queue.push(child);
    }
  }
  // A cycle cannot be registered; should one appear anyway, its nodes keep whatever rank they reached.
  for (const id of ids) if (!rank.has(id)) rank.set(id, 0);
  return rank;
}

/**
 * Left-to-right layout in execution order. Columns come from the longest path from a root, so
 * adding a fan-out's children (which all sit in the fan-out's one column) never moves another
 * stop to a different column. A column is as wide as its widest node. Dagre orders the nodes
 * within a column and gives their vertical positions; `inline` lists node ids (a fan-out's
 * children in index order) whose vertical slots are reassigned top to bottom in that order.
 */
export function layoutGraph(nodes: readonly LayoutNode[], edges: readonly LayoutEdge[], inline: readonly (readonly string[])[] = []): MetroLayout {
  const centers = new Map<string, Point>();
  if (nodes.length === 0) return { centers, ranks: new Map(), width: 0, height: 0 };

  const ids = nodes.map((n) => n.id);
  const known = new Set(ids);
  const size = new Map(nodes.map((n) => [n.id, n]));
  const valid = edges.filter((e) => known.has(e.source) && known.has(e.target) && e.source !== e.target);
  const ranks = longestPathRanks(ids, valid);

  const g = new dagre.graphlib.Graph<GraphLabel, NodeLabel, EdgeLabel>();
  g.setGraph({ rankdir: 'LR', ranksep: COLUMN_STEP - DISC, nodesep: ROW_GAP, marginx: 0, marginy: 0 });
  g.setDefaultEdgeLabel(() => ({}));
  for (const n of nodes) g.setNode(n.id, { width: n.width, height: n.height });
  // The edge on each node's longest path is heavy and exactly as long as the rank gap, so dagre
  // keeps the same columns and only decides the order within them.
  const critical = new Set<string>();
  for (const id of ids) {
    const r = ranks.get(id) ?? 0;
    const parent = valid.find((e) => e.target === id && (ranks.get(e.source) ?? 0) === r - 1);
    if (parent) critical.add(`${parent.source}->${id}`);
  }
  const hasParent = new Set<string>();
  for (const e of valid) {
    const span = Math.max(1, (ranks.get(e.target) ?? 0) - (ranks.get(e.source) ?? 0));
    g.setEdge(e.source, e.target, { minlen: span, weight: critical.has(`${e.source}->${e.target}`) ? 1000 : 1 });
    hasParent.add(e.target);
  }
  g.setNode(LAYOUT_ROOT, { width: 0, height: 0 });
  for (const id of ids) {
    if (!hasParent.has(id)) g.setEdge(LAYOUT_ROOT, id, { weight: 100, minlen: 1 });
  }

  dagre.layout(g);

  const ys = new Map<string, number>(ids.map((id) => [id, g.node(id).y ?? 0]));

  // Never let two nodes of one column overlap, whatever dagre decided.
  const columns = new Map<number, string[]>();
  for (const id of ids) {
    const r = ranks.get(id) ?? 0;
    columns.set(r, [...(columns.get(r) ?? []), id]);
  }
  for (const column of columns.values()) {
    column.sort((a, b) => (ys.get(a) ?? 0) - (ys.get(b) ?? 0));
    for (let i = 1; i < column.length; i++) {
      const prev = column[i - 1] ?? '';
      const cur = column[i] ?? '';
      const min = (ys.get(prev) ?? 0) + (size.get(prev)?.height ?? DISC) / 2 + ROW_GAP + (size.get(cur)?.height ?? DISC) / 2;
      if ((ys.get(cur) ?? 0) < min) ys.set(cur, min);
    }
  }

  // A fan-out's children read top to bottom by index.
  for (const group of inline) {
    const present = group.filter((id) => ys.has(id));
    const slots = present.map((id) => ys.get(id) ?? 0).sort((a, b) => a - b);
    present.forEach((id, i) => ys.set(id, slots[i] ?? 0));
  }

  // Column widths and x centres; a disc-only graph keeps the 145 px grid.
  const maxRank = Math.max(...ids.map((id) => ranks.get(id) ?? 0));
  const widths: number[] = [];
  for (let r = 0; r <= maxRank; r++) {
    const widest = Math.max(DISC, ...(columns.get(r) ?? []).map((id) => Math.max(size.get(id)?.width ?? DISC, size.get(id)?.slot ?? 0)));
    widths.push(widest > DISC ? Math.max(COLUMN_STEP, widest + WIDE_GAP) : COLUMN_STEP);
  }
  const xOf: number[] = [];
  let left = PAD_X - COLUMN_STEP / 2;
  for (const w of widths) {
    xOf.push(left + w / 2);
    left += w;
  }

  // A wide node keeps a little room above it for its selection ring.
  const top = Math.min(
    ...ids.map((id) => {
      const h = size.get(id)?.height ?? DISC;
      return (ys.get(id) ?? 0) - h / 2 - (h > DISC ? BOX_RING : 0);
    }),
  );
  let width = 0;
  let height = 0;
  for (const id of ids) {
    const n = size.get(id);
    const w = n?.width ?? DISC;
    const h = n?.height ?? DISC;
    const point = { x: xOf[ranks.get(id) ?? 0] ?? PAD_X, y: Math.round((ys.get(id) ?? 0) - top - h / 2) + h / 2 };
    centers.set(id, point);
    width = Math.max(width, point.x + Math.max(w / 2, LABEL_WIDTH / 2));
    height = Math.max(height, h > DISC ? point.y + h / 2 + PAD_BOTTOM_BOX : point.y + PAD_BOTTOM);
  }
  return { centers, ranks, width, height };
}

/** Layout of plain task stops (every node a disc), keyed by task key. */
export function layoutMetro(taskKeys: readonly string[], edges: readonly { parent: string; child: string }[]): MetroLayout {
  return layoutGraph(
    taskKeys.map((id) => ({ id, width: DISC, height: DISC })),
    edges.map((e) => ({ source: e.parent, target: e.child })),
  );
}

export type EdgeKind = 'done' | 'active' | 'waiting';

/** Done once the parent succeeded; active when that hands straight into a running child. */
export function edgeKind(parent: TaskState | undefined, child: TaskState | undefined): EdgeKind {
  if (parent !== 'SUCCEEDED') return 'waiting';
  return child === 'RUNNING' ? 'active' : 'done';
}

/** Horizontal S-curve between two disc centres, control points at the midpoint column. */
export function edgePath(sx: number, sy: number, tx: number, ty: number): string {
  const mx = (sx + tx) / 2;
  return `M ${sx} ${sy} C ${mx} ${sy}, ${mx} ${ty}, ${tx} ${ty}`;
}
