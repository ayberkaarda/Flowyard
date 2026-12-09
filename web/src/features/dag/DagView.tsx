import { Handle, Position, ReactFlow, type Edge, type EdgeProps, type Node, type NodeProps } from '@xyflow/react';
import '@xyflow/react/dist/base.css';
import { memo, useLayoutEffect, useMemo, useRef, useState } from 'react';
import type { RerunPlan } from '../../api/history';
import type { RunEdge, RunFanOut, RunTask } from '../../api/types';
import { Icon, StateGlyph } from '../../components/icons';
import { displayStateOf, type DisplayState } from '../../domain/taskState';
import { joinCaption, nodeCaption, placeholderCaption } from './caption';
import { GroupNodeView, type GroupNodeData } from './GroupNode';
import { buildGraphView, fanInProgress, graphShape, nodeSize, summarizeChildren, type PlaceholderStatus } from './graphView';
import { DISC, DISC_SELECTED, LABEL_WIDTH, edgePath, layoutGraph, type EdgeKind, type MetroLayout } from './layout';

interface MetroNodeData extends Record<string, unknown> {
  task: RunTask;
  display: DisplayState;
  caption: string;
  selected: boolean;
  entering: boolean;
  /** Changed by the transaction shown in replay. */
  changed: boolean;
  /** What a re-run would do with this task (the re-run preview). */
  plan: RerunPlan | null;
  onSelect: (key: string) => void;
}

const PLAN_CAPTION: Record<RerunPlan, string> = { COPY: 'copy, output reused', RERUN: 're-run', RUN: 'runs again', DROP: 'dropped' };

interface PlaceholderNodeData extends Record<string, unknown> {
  fanOutKey: string;
  status: PlaceholderStatus;
  caption: string;
  entering: boolean;
}

type MetroNode = Node<MetroNodeData, 'metro'>;
type PlaceholderNode = Node<PlaceholderNodeData, 'placeholder'>;
type GroupNode = Node<GroupNodeData, 'group'>;
type AnyNode = MetroNode | PlaceholderNode | GroupNode;

interface MetroEdgeData extends Record<string, unknown> {
  kind: EdgeKind;
  path: string;
}

type MetroEdge = Edge<MetroEdgeData, 'metro'>;

const HANDLE_STYLE = { left: '50%', top: '50%', width: 1, height: 1, minWidth: 0, minHeight: 0, border: 0, background: 'transparent', opacity: 0, transform: 'none' } as const;

const MetroNodeView = memo(function MetroNodeView({ data }: NodeProps<MetroNode>) {
  const { task, display, caption, selected, entering, changed, plan, onSelect } = data;
  const size = selected ? DISC_SELECTED : DISC;
  const copied = !!task.copiedFrom;
  const label = plan ? `${task.key}, ${PLAN_CAPTION[plan]}` : `${task.key}, ${caption}${copied ? ', copied from the source run' : ''}${changed ? ', changed here' : ''}`;
  return (
    <div className={`mnode${entering ? ' is-entering' : ''}`} style={{ width: size, height: size }}>
      <Handle type="target" position={Position.Left} isConnectable={false} style={HANDLE_STYLE} />
      <button
        type="button"
        className={`gn dot s-${display}${selected ? ' sel' : ''}${changed ? ' is-changed' : ''}${plan ? ` pl pl-${plan.toLowerCase()}` : ''}`}
        style={{ width: size, height: size }}
        aria-label={label}
        aria-pressed={selected}
        data-task-key={task.key}
        data-state={task.state}
        data-changed={changed ? 'true' : undefined}
        data-copied={copied ? 'true' : undefined}
        data-plan={plan ?? undefined}
        onClick={() => {
          onSelect(task.key);
        }}
      >
        <StateGlyph state={display} size={selected ? 24 : 20} strokeWidth={2.2} />
      </button>
      {task.attempt >= 2 && !plan && (
        <span className="gn-badge disp" aria-hidden="true">
          {task.attempt}
        </span>
      )}
      {copied && !plan && (
        <span className="gn-copy" aria-hidden="true" title="Copied from the source run">
          <Icon name="copy" size={12} strokeWidth={2.4} />
        </span>
      )}
      <div className={`gl s-${display}${changed ? ' gl--changed' : ''}`} style={{ width: LABEL_WIDTH, left: size / 2 - LABEL_WIDTH / 2, top: size + 9 }} aria-hidden="true">
        <b>{task.key}</b>
        <i>{plan ? PLAN_CAPTION[plan] : copied && task.state === 'SUCCEEDED' ? 'copied' : caption}</i>
      </div>
      <Handle type="source" position={Position.Right} isConnectable={false} style={HANDLE_STYLE} />
    </div>
  );
});

const PlaceholderNodeView = memo(function PlaceholderNodeView({ data }: NodeProps<PlaceholderNode>) {
  const { fanOutKey, status, caption, entering } = data;
  const labelState = status === 'blocked' ? 'upstream' : status === 'empty' ? 'succeeded' : 'pending';
  return (
    <div className={`mnode${entering ? ' is-entering' : ''}`} style={{ width: DISC, height: DISC }}>
      <Handle type="target" position={Position.Left} isConnectable={false} style={HANDLE_STYLE} />
      {status !== 'empty' && <span className={`ph ph--ghost ph--${status}`} aria-hidden="true" />}
      <div
        className={`ph ph--${status}`}
        role="img"
        aria-label={`${fanOutKey}, fan-out, ${caption}`}
        data-fanout-key={fanOutKey}
        data-fanout-status={status}
      >
        {status === 'blocked' ? <StateGlyph state="upstream" size={20} strokeWidth={2.2} /> : <Icon name="fan" size={20} strokeWidth={2} />}
      </div>
      <div className={`gl s-${labelState}`} style={{ width: LABEL_WIDTH, left: DISC / 2 - LABEL_WIDTH / 2, top: DISC + 9 }} aria-hidden="true">
        <b>{fanOutKey}</b>
        <i>{caption}</i>
      </div>
      <Handle type="source" position={Position.Right} isConnectable={false} style={HANDLE_STYLE} />
    </div>
  );
});

function MetroEdgeView({ data }: EdgeProps<MetroEdge>) {
  if (!data) return null;
  // The path is also set as a CSS property so a moved stop's edges glide with it.
  return <path className={`medge medge--${data.kind}`} d={data.path} style={{ d: `path("${data.path}")` }} fill="none" />;
}

const nodeTypes = { metro: MetroNodeView, placeholder: PlaceholderNodeView, group: GroupNodeView };
const edgeTypes = { metro: MetroEdgeView };

const NO_FAN_OUTS: readonly RunFanOut[] = [];
const NONE: ReadonlySet<string> = new Set();
const noop = () => undefined;

export interface DagViewProps {
  tasks: RunTask[];
  edges: RunEdge[];
  /** Fan-out templates of the run (GET /runs/{id} `fanOuts`). */
  fanOuts?: readonly RunFanOut[];
  /** Fan-out keys whose group is open as a dot matrix. */
  expanded?: ReadonlySet<string>;
  onToggleGroup?: (fanOutKey: string) => void;
  selectedKey: string | null;
  onSelect: (key: string) => void;
  now: number;
  /** Keys of the tasks the replayed transaction changed. */
  highlighted?: ReadonlySet<string>;
  /** A re-run plan per key: colours the graph by plan instead of state. */
  plan?: ReadonlyMap<string, RerunPlan>;
}

const NO_PLAN: ReadonlyMap<string, RerunPlan> = new Map();

function runLayout(shape: string): MetroLayout {
  const [nodes, edges, inline] = JSON.parse(shape) as [[string, number, number, number][], [string, string][], string[][]];
  return layoutGraph(
    nodes.map(([id, width, height, slot]) => ({ id, width, height, slot })),
    edges.map(([source, target]) => ({ source, target })),
    inline,
  );
}

/**
 * The run as a metro map: one stop per task, left to right in execution order, and for each
 * fan-out a placeholder, its children, or one group node. Layout depends only on the graph's
 * shape, so live state changes repaint stops without moving them; when the shape grows, moved
 * stops glide to their new place and new ones fade in.
 */
export function DagView({
  tasks,
  edges,
  fanOuts = NO_FAN_OUTS,
  expanded = NONE,
  onToggleGroup,
  selectedKey,
  onSelect,
  now,
  highlighted = NONE,
  plan = NO_PLAN,
}: DagViewProps) {
  const view = useMemo(() => buildGraphView({ tasks, edges, fanOuts, expanded }), [tasks, edges, fanOuts, expanded]);
  const shape = useMemo(() => graphShape(view), [view]);
  const layout = useMemo(() => runLayout(shape), [shape]);

  // Nodes that were not on the previous layout fade in (the first layout shows all at once).
  const [seen, setSeen] = useState<{ layout: MetroLayout; entering: ReadonlySet<string> }>({ layout, entering: new Set() });
  if (seen.layout !== layout) {
    const before = seen.layout.centers;
    setSeen({ layout, entering: new Set([...layout.centers.keys()].filter((id) => before.size > 0 && !before.has(id))) });
  }
  const entering = seen.layout === layout ? seen.entering : NONE;

  // Keep the page still when stops above the viewport move: follow the fan-out's source.
  const scrollRef = useRef<HTMLDivElement>(null);
  const previous = useRef<MetroLayout | null>(null);
  useLayoutEffect(() => {
    const before = previous.current;
    previous.current = layout;
    const box = scrollRef.current;
    if (!before || !box || before === layout) return;
    const anchors = [...fanOuts.map((f) => f.from), ...layout.centers.keys()];
    const anchor = anchors.find((id) => before.centers.has(id) && layout.centers.has(id));
    if (!anchor) return;
    const delta = (layout.centers.get(anchor)?.y ?? 0) - (before.centers.get(anchor)?.y ?? 0);
    if (delta !== 0 && box.getBoundingClientRect().top < 0) window.scrollBy(0, delta);
  }, [layout, fanOuts]);

  const joins = useMemo(() => fanInProgress(tasks, fanOuts), [tasks, fanOuts]);
  const byKey = useMemo(() => new Map(tasks.map((t) => [t.key, t])), [tasks]);
  const toggle = onToggleGroup ?? noop;

  const nodes = useMemo<AnyNode[]>(
    () =>
      view.nodes.map((node): AnyNode => {
        const center = layout.centers.get(node.id) ?? { x: 0, y: 0 };
        const isEntering = entering.has(node.id);
        if (node.kind === 'task') {
          const { task } = node;
          const selected = task.key === selectedKey;
          const size = selected ? DISC_SELECTED : DISC;
          const display = displayStateOf(task, now);
          const progress = joins.get(task.key);
          const caption =
            task.state === 'PENDING' && progress && progress.waitingFor.length === 0 && progress.total > 0
              ? joinCaption(progress.done, progress.total)
              : nodeCaption(task, display, now);
          return {
            id: node.id,
            type: 'metro',
            position: { x: center.x - size / 2, y: center.y - size / 2 },
            width: size,
            height: size,
            data: { task, display, caption, selected, entering: isEntering, changed: highlighted.has(task.key), plan: plan.get(task.key) ?? null, onSelect },
            draggable: false,
            selectable: false,
            focusable: false,
            zIndex: selected ? 2 : 1,
          };
        }
        if (node.kind === 'placeholder') {
          const caption = placeholderCaption(node.status, node.fanOut.from, byKey.get(node.fanOut.from)?.state);
          return {
            id: node.id,
            type: 'placeholder',
            position: { x: center.x - DISC / 2, y: center.y - DISC / 2 },
            width: DISC,
            height: DISC,
            data: { fanOutKey: node.fanOut.key, status: node.status, caption, entering: isEntering },
            draggable: false,
            selectable: false,
            focusable: false,
            zIndex: 1,
          };
        }
        const { width, height } = nodeSize(node);
        const summary = summarizeChildren(node.children, now);
        const holdsSelection = node.children.some((c) => c.key === selectedKey);
        return {
          id: node.id,
          type: 'group',
          position: { x: center.x - width / 2, y: center.y - height / 2 },
          width,
          height,
          data: {
            fanOutKey: node.fanOut.key,
            children: node.children,
            expanded: node.expanded,
            summary,
            selectedKey: holdsSelection ? selectedKey : null,
            entering: isEntering,
            now,
            onSelect,
            onToggle: toggle,
            highlighted,
            plan,
          },
          draggable: false,
          selectable: false,
          focusable: false,
          zIndex: holdsSelection ? 2 : 1,
        };
      }),
    [view, layout, entering, selectedKey, onSelect, now, joins, byKey, toggle, highlighted, plan],
  );

  const flowEdges = useMemo<MetroEdge[]>(() => {
    const widthOf = new Map(view.nodes.map((n) => [n.id, nodeSize(n).width]));
    return view.edges.flatMap((edge) => {
      const s = layout.centers.get(edge.source);
      const t = layout.centers.get(edge.target);
      if (!s || !t) return [];
      // Wide nodes (groups) are joined at their sides; discs at their centres, under the disc.
      const sw = widthOf.get(edge.source) ?? DISC;
      const tw = widthOf.get(edge.target) ?? DISC;
      const sx = sw > DISC ? s.x + sw / 2 : s.x;
      const tx = tw > DISC ? t.x - tw / 2 : t.x;
      return [
        {
          id: edge.id,
          source: edge.source,
          target: edge.target,
          type: 'metro',
          selectable: false,
          focusable: false,
          // Active and done paths draw over waiting ones.
          zIndex: edge.kind === 'waiting' ? 0 : 1,
          data: { kind: edge.kind, path: edgePath(sx, s.y, tx, t.y) },
        },
      ];
    });
  }, [view, layout]);

  return (
    <div className="metro-scroll" ref={scrollRef}>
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
