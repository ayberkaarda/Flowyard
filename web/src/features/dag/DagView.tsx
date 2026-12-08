import { Handle, Position, ReactFlow, type Edge, type EdgeProps, type Node, type NodeProps } from '@xyflow/react';
import '@xyflow/react/dist/base.css';
import { memo, useMemo } from 'react';
import type { RunEdge, RunTask } from '../../api/types';
import { StateGlyph } from '../../components/icons';
import { displayStateOf, type DisplayState } from '../../domain/taskState';
import { nodeCaption } from './caption';
import { DISC, DISC_SELECTED, LABEL_WIDTH, edgeKind, edgePath, layoutMetro, type EdgeKind } from './layout';

interface MetroNodeData extends Record<string, unknown> {
  task: RunTask;
  display: DisplayState;
  caption: string;
  selected: boolean;
  onSelect: (key: string) => void;
}

type MetroNode = Node<MetroNodeData, 'metro'>;

interface MetroEdgeData extends Record<string, unknown> {
  kind: EdgeKind;
  path: string;
}

type MetroEdge = Edge<MetroEdgeData, 'metro'>;

const HANDLE_STYLE = { left: '50%', top: '50%', width: 1, height: 1, minWidth: 0, minHeight: 0, border: 0, background: 'transparent', opacity: 0, transform: 'none' } as const;

const MetroNodeView = memo(function MetroNodeView({ data }: NodeProps<MetroNode>) {
  const { task, display, caption, selected, onSelect } = data;
  const size = selected ? DISC_SELECTED : DISC;
  return (
    <div className="mnode" style={{ width: size, height: size }}>
      <Handle type="target" position={Position.Left} isConnectable={false} style={HANDLE_STYLE} />
      <button
        type="button"
        className={`gn dot s-${display}${selected ? ' sel' : ''}`}
        style={{ width: size, height: size }}
        aria-label={`${task.key}, ${caption}`}
        aria-pressed={selected}
        data-task-key={task.key}
        data-state={task.state}
        onClick={() => {
          onSelect(task.key);
        }}
      >
        <StateGlyph state={display} size={selected ? 24 : 20} strokeWidth={2.2} />
      </button>
      {task.attempt >= 2 && (
        <span className="gn-badge disp" aria-hidden="true">
          {task.attempt}
        </span>
      )}
      <div className={`gl s-${display}`} style={{ width: LABEL_WIDTH, left: size / 2 - LABEL_WIDTH / 2, top: size + 9 }} aria-hidden="true">
        <b>{task.key}</b>
        <i>{caption}</i>
      </div>
      <Handle type="source" position={Position.Right} isConnectable={false} style={HANDLE_STYLE} />
    </div>
  );
});

function MetroEdgeView({ data }: EdgeProps<MetroEdge>) {
  if (!data) return null;
  return <path className={`medge medge--${data.kind}`} d={data.path} fill="none" />;
}

const nodeTypes = { metro: MetroNodeView };
const edgeTypes = { metro: MetroEdgeView };

export interface DagViewProps {
  tasks: RunTask[];
  edges: RunEdge[];
  selectedKey: string | null;
  onSelect: (key: string) => void;
  now: number;
}

/**
 * The run as a metro map: one stop per task, left to right in execution order. Layout depends
 * only on the graph's shape, so live state changes repaint stops without moving them.
 */
export function DagView({ tasks, edges, selectedKey, onSelect, now }: DagViewProps) {
  const shape = useMemo(
    () => JSON.stringify([tasks.map((t) => t.key), edges.map((e) => [e.parent, e.child])]),
    [tasks, edges],
  );
  const layout = useMemo(() => {
    const [taskKeys, pairs] = JSON.parse(shape) as [string[], [string, string][]];
    return layoutMetro(taskKeys, pairs.map(([parent, child]) => ({ parent, child })));
  }, [shape]);

  const nodes = useMemo<MetroNode[]>(
    () =>
      tasks.map((task) => {
        const center = layout.centers.get(task.key) ?? { x: 0, y: 0 };
        const selected = task.key === selectedKey;
        const size = selected ? DISC_SELECTED : DISC;
        const display = displayStateOf(task, now);
        return {
          id: task.key,
          type: 'metro',
          position: { x: center.x - size / 2, y: center.y - size / 2 },
          width: size,
          height: size,
          data: { task, display, caption: nodeCaption(task, display, now), selected, onSelect },
          draggable: false,
          selectable: false,
          focusable: false,
          zIndex: selected ? 2 : 1,
        };
      }),
    [tasks, layout, selectedKey, onSelect, now],
  );

  const flowEdges = useMemo<MetroEdge[]>(() => {
    const byKey = new Map(tasks.map((t) => [t.key, t]));
    return edges.flatMap((edge) => {
      const s = layout.centers.get(edge.parent);
      const t = layout.centers.get(edge.child);
      if (!s || !t) return [];
      const kind = edgeKind(byKey.get(edge.parent)?.state, byKey.get(edge.child)?.state);
      return [
        {
          id: `${edge.parent}->${edge.child}`,
          source: edge.parent,
          target: edge.child,
          type: 'metro',
          selectable: false,
          focusable: false,
          // Active and done paths draw over waiting ones.
          zIndex: kind === 'waiting' ? 0 : 1,
          data: { kind, path: edgePath(s.x, s.y, t.x, t.y) },
        },
      ];
    });
  }, [tasks, edges, layout]);

  return (
    <div className="metro-scroll">
      <div className="metro" style={{ width: layout.width, height: layout.height }}>
        <ReactFlow
          nodes={nodes}
          edges={flowEdges}
          nodeTypes={nodeTypes}
          edgeTypes={edgeTypes}
          defaultViewport={{ x: 0, y: 0, zoom: 1 }}
          minZoom={1}
          maxZoom={1}
          nodesDraggable={false}
          nodesConnectable={false}
          nodesFocusable={false}
          edgesFocusable={false}
          elementsSelectable={false}
          panOnDrag={false}
          panOnScroll={false}
          zoomOnScroll={false}
          zoomOnPinch={false}
          zoomOnDoubleClick={false}
          preventScrolling={false}
          disableKeyboardA11y
        />
      </div>
    </div>
  );
}
