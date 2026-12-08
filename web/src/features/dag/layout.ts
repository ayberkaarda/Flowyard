import type { EdgeLabel, GraphLabel, NodeLabel } from '@dagrejs/dagre';
import dagre from '@dagrejs/dagre';
import type { Edge, Node } from '@xyflow/react';
import { Position } from '@xyflow/react';
import type { DagGraph, DagTask } from './types';

export const NODE_WIDTH = 228;
export const NODE_HEIGHT = 64;

const LAYOUT_ROOT = '__layout_root__';

export type TaskNodeData = DagTask & Record<string, unknown>;
export type TaskFlowNode = Node<TaskNodeData, 'task'>;

export interface LayoutOptions {
  direction?: 'LR' | 'TB';
  rankSep?: number;
  nodeSep?: number;
}

/**
 * Lays a DAG out with dagre and converts it to React Flow nodes and edges.
 * Positions are top-left corners, as React Flow expects, normalised to start at the origin.
 */
export function layoutDag(
  graph: DagGraph,
  { direction = 'LR', rankSep = 72, nodeSep = 20 }: LayoutOptions = {},
): { nodes: TaskFlowNode[]; edges: Edge[] } {
  const g = new dagre.graphlib.Graph<GraphLabel, NodeLabel, EdgeLabel>();
  g.setGraph({ rankdir: direction, ranksep: rankSep, nodesep: nodeSep, marginx: 0, marginy: 0 });
  g.setDefaultEdgeLabel(() => ({}));

  for (const task of graph.tasks) {
    g.setNode(task.key, { width: NODE_WIDTH, height: NODE_HEIGHT });
  }
  for (const edge of graph.edges) {
    g.setEdge(edge.parent, edge.child);
  }

  // Anchor every root task to the first column. Without this, dagre's ranker pulls short
  // branches towards their sink, so a root can land mid-graph. A hidden source with heavy
  // edges to each root makes "start as early as possible" the cheapest ranking.
  const children = new Set(graph.edges.map((e) => e.child));
  g.setNode(LAYOUT_ROOT, { width: 0, height: 0 });
  for (const task of graph.tasks) {
    if (!children.has(task.key)) g.setEdge(LAYOUT_ROOT, task.key, { weight: 100, minlen: 1 });
  }

  dagre.layout(g);

  const corners = graph.tasks.map((task) => {
    const { x = 0, y = 0 } = g.node(task.key);
    return { x: x - NODE_WIDTH / 2, y: y - NODE_HEIGHT / 2 };
  });
  // Remove the space the hidden root occupied.
  const minX = Math.min(...corners.map((c) => c.x));
  const minY = Math.min(...corners.map((c) => c.y));

  const horizontal = direction === 'LR';
  const byKey = new Map(graph.tasks.map((t) => [t.key, t]));

  const nodes: TaskFlowNode[] = graph.tasks.map((task, i) => {
    const corner = corners[i] ?? { x: 0, y: 0 };
    return {
      id: task.key,
      type: 'task',
      position: { x: corner.x - minX, y: corner.y - minY },
      data: { ...task },
      width: NODE_WIDTH,
      height: NODE_HEIGHT,
      sourcePosition: horizontal ? Position.Right : Position.Bottom,
      targetPosition: horizontal ? Position.Left : Position.Top,
      draggable: false,
    };
  });

  const edges: Edge[] = graph.edges.map((edge) => {
    const parentState = byKey.get(edge.parent)?.state;
    const childState = byKey.get(edge.child)?.state;
    const satisfied = parentState === 'SUCCEEDED';
    return {
      id: `${edge.parent}->${edge.child}`,
      source: edge.parent,
      target: edge.child,
      type: 'smoothstep',
      animated: satisfied && childState === 'RUNNING',
      className: satisfied ? 'dag-edge dag-edge--satisfied' : 'dag-edge',
    };
  });

  return { nodes, edges };
}
