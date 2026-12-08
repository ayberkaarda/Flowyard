import '@xyflow/react/dist/base.css';
import { Background, BackgroundVariant, Controls, ReactFlow } from '@xyflow/react';
import { useMemo } from 'react';
import { layoutDag } from './layout';
import { TaskNode } from './TaskNode';
import type { DagGraph } from './types';

const nodeTypes = { task: TaskNode };

interface DagViewProps {
  graph: DagGraph;
  ariaLabel: string;
}

export function DagView({ graph, ariaLabel }: DagViewProps) {
  const { nodes, edges } = useMemo(() => layoutDag(graph), [graph]);

  return (
    <div className="dag-view" role="figure" aria-label={ariaLabel}>
      <ReactFlow
        nodes={nodes}
        edges={edges}
        nodeTypes={nodeTypes}
        forceColorMode="dark"
        fitView
        fitViewOptions={{ padding: 28, maxZoom: 1 }}
        minZoom={0.4}
        maxZoom={1.75}
        nodesDraggable={false}
        nodesConnectable={false}
        elementsSelectable={false}
        zoomOnScroll={false}
        panOnScroll={false}
        preventScrolling={false}
        proOptions={{ hideAttribution: true }}
      >
        <Background variant={BackgroundVariant.Dots} gap={20} size={1} color="var(--canvas-dot)" />
        <Controls showInteractive={false} position="bottom-right" />
      </ReactFlow>
    </div>
  );
}
