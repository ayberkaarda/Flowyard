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

export interface Point {
  x: number;
  y: number;
}

export interface MetroLayout {
  /** Disc centres by task key, in canvas pixels. */
  centers: Map<string, Point>;
  width: number;
  height: number;
}

/**
 * Left-to-right layout in execution order. Dagre ranks the tasks; a hidden source tied to every
 * root keeps roots in the first column (otherwise short branches drift towards their sink).
 */
export function layoutMetro(taskKeys: readonly string[], edges: readonly { parent: string; child: string }[]): MetroLayout {
  const centers = new Map<string, Point>();
  if (taskKeys.length === 0) return { centers, width: 0, height: 0 };

  const g = new dagre.graphlib.Graph<GraphLabel, NodeLabel, EdgeLabel>();
  g.setGraph({ rankdir: 'LR', ranksep: COLUMN_STEP - DISC, nodesep: ROW_STEP - DISC, marginx: 0, marginy: 0 });
  g.setDefaultEdgeLabel(() => ({}));
  const known = new Set(taskKeys);
  for (const key of taskKeys) g.setNode(key, { width: DISC, height: DISC });
  const children = new Set<string>();
  for (const edge of edges) {
    if (!known.has(edge.parent) || !known.has(edge.child)) continue;
    g.setEdge(edge.parent, edge.child);
    children.add(edge.child);
  }
  g.setNode(LAYOUT_ROOT, { width: 0, height: 0 });
  for (const key of taskKeys) {
    if (!children.has(key)) g.setEdge(LAYOUT_ROOT, key, { weight: 100, minlen: 1 });
  }

  dagre.layout(g);

  const raw = taskKeys.map((key) => {
    const { x = 0, y = 0 } = g.node(key);
    return { key, x, y };
  });
  const minX = Math.min(...raw.map((p) => p.x));
  const minY = Math.min(...raw.map((p) => p.y));
  let maxX = 0;
  let maxY = 0;
  for (const p of raw) {
    // Snap columns to the grid; rows keep dagre's centring between lanes.
    const column = Math.round((p.x - minX) / COLUMN_STEP);
    const point = { x: PAD_X + column * COLUMN_STEP, y: PAD_TOP + Math.round(p.y - minY) };
    centers.set(p.key, point);
    maxX = Math.max(maxX, point.x);
    maxY = Math.max(maxY, point.y);
  }
  return { centers, width: maxX + PAD_X, height: maxY + PAD_BOTTOM };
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
