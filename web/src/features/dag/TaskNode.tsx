import type { NodeProps } from '@xyflow/react';
import { Handle } from '@xyflow/react';
import { memo } from 'react';
import { TASK_STATE_META, stateColors } from '../../domain/taskState';
import { StateGlyph } from '../../components/StateGlyph';
import type { TaskFlowNode } from './layout';

function TaskNodeComponent({ data, sourcePosition, targetPosition }: NodeProps<TaskFlowNode>) {
  const colors = stateColors(data.state);
  const meta = TASK_STATE_META[data.state];
  const showAttempt = data.attempt > 1 || data.state === 'FAILED_RETRYABLE' || data.state === 'DEAD';

  return (
    <div
      className="task-node"
      data-state={data.state}
      style={{ '--node-fg': colors.fg, '--node-bg': colors.bg, '--node-line': colors.line } as React.CSSProperties}
      title={`${data.key} · ${meta.label}: ${meta.description}`}
    >
      {targetPosition && <Handle type="target" position={targetPosition} isConnectable={false} />}
      <div className="task-node__head">
        <StateGlyph state={data.state} size={14} />
        <span className="task-node__key">{data.key}</span>
      </div>
      <div className="task-node__meta">
        <span className="task-node__state">{meta.label}</span>
        <span className="task-node__handler">
          {data.handler}
          {showAttempt && (
            <span className="task-node__attempt">
              {' '}
              · {data.attempt}/{data.maxAttempts}
            </span>
          )}
        </span>
      </div>
      {sourcePosition && <Handle type="source" position={sourcePosition} isConnectable={false} />}
    </div>
  );
}

export const TaskNode = memo(TaskNodeComponent);
