import { Handle, Position, type Node, type NodeProps } from '@xyflow/react';
import { memo, useEffect, useRef, type KeyboardEvent } from 'react';
import type { RerunPlan } from '../../api/history';
import type { RunTask } from '../../api/types';
import { Icon } from '../../components/icons';
import { StateDot } from '../../components/ui';
import { DISPLAY_STATE_META, displayStateOf } from '../../domain/taskState';
import { groupCounts, groupCountsText } from './caption';
import { cellLabel, groupMarks, groupMarksText } from './groupMarks';
import { matrixColumns, type GroupSummary } from './graphView';
import { StateBar } from './StateBar';

export interface GroupNodeData extends Record<string, unknown> {
  fanOutKey: string;
  /** Children in index order. */
  children: RunTask[];
  expanded: boolean;
  summary: GroupSummary;
  /** The selected task when it is one of this group's children, else null. */
  selectedKey: string | null;
  entering: boolean;
  now: number;
  onSelect: (key: string) => void;
  onToggle: (fanOutKey: string) => void;
  /** Children the replayed transaction changed. */
  highlighted: ReadonlySet<string>;
  /** A re-run plan per key (the re-run preview). */
  plan: ReadonlyMap<string, RerunPlan>;
}

type GroupFlowNode = Node<GroupNodeData, 'group'>;

const HANDLE_STYLE = { left: '50%', top: '50%', width: 1, height: 1, minWidth: 0, minHeight: 0, border: 0, background: 'transparent', opacity: 0, transform: 'none' } as const;

function Matrix({ data }: { data: GroupNodeData }) {
  const { children, selectedKey, now, onSelect, highlighted, plan } = data;
  const cols = matrixColumns(children.length);
  const selectedIndex = children.findIndex((c) => c.key === selectedKey);
  const tabStop = selectedIndex >= 0 ? selectedIndex : 0;

  const move = (e: KeyboardEvent<HTMLDivElement>) => {
    const from = Number((e.target as HTMLElement).dataset.index);
    if (!Number.isInteger(from)) return;
    const step: Record<string, number> = { ArrowRight: 1, ArrowLeft: -1, ArrowDown: cols, ArrowUp: -cols, Home: -from, End: children.length - 1 - from };
    const delta = step[e.key];
    if (delta === undefined) return;
    e.preventDefault();
    const to = Math.min(children.length - 1, Math.max(0, from + delta));
    e.currentTarget.querySelector<HTMLButtonElement>(`[data-index="${String(to)}"]`)?.focus();
  };

  return (
    <div className="mx" style={{ gridTemplateColumns: `repeat(${cols}, var(--fy-matrix-cell))` }} onKeyDown={move}>
      {children.map((child, i) => {
        const display = displayStateOf(child, now);
        const selected = child.key === selectedKey;
        const changed = highlighted.has(child.key);
        const p = plan.get(child.key);
        return (
          <button
            key={child.id}
            type="button"
            className={`md s-${display}${selected ? ' sel' : ''}${changed ? ' is-changed' : ''}${child.copiedFrom ? ' is-copied' : ''}${p ? ` pl-${p.toLowerCase()}` : ''}`}
            data-task-key={child.key}
            data-state={child.state}
            data-changed={changed ? 'true' : undefined}
            data-copied={child.copiedFrom ? 'true' : undefined}
            data-plan={p}
            data-index={i}
            tabIndex={i === tabStop ? 0 : -1}
            aria-label={cellLabel(child, DISPLAY_STATE_META[display].label, changed, p)}
            aria-pressed={selected}
            title={`${child.key} · ${DISPLAY_STATE_META[display].label}`}
            onClick={() => {
              onSelect(child.key);
            }}
          >
            <i />
          </button>
        );
      })}
    </div>
  );
}

/**
 * A fan-out with more children than fit as stops: a card with the count, a bar split by state
 * and the counts per state. Clicking it (or Enter) opens a dot per child in index order.
 */
export const GroupNodeView = memo(function GroupNodeView({ data }: NodeProps<GroupFlowNode>) {
  const { fanOutKey, children, expanded, summary, selectedKey, entering, onToggle } = data;
  const closeRef = useRef<HTMLButtonElement>(null);
  const cardRef = useRef<HTMLButtonElement>(null);
  const wasExpanded = useRef(expanded);

  // Keep focus inside the node when it swaps between card and matrix.
  useEffect(() => {
    if (wasExpanded.current === expanded) return;
    wasExpanded.current = expanded;
    if (document.activeElement && document.activeElement !== document.body) return;
    if (expanded) closeRef.current?.focus();
    else cardRef.current?.focus();
  }, [expanded]);

  const counts = groupCounts(summary.counts);
  const marks = groupMarksText(groupMarks(children, data.highlighted, data.plan));
  const head = (
    <>
      <StateDot state={summary.state} size={26} ring={2} glyph={13} />
      <b className="grp__key">{fanOutKey}</b>
      <span className="disp grp__n">×{children.length}</span>
    </>
  );

  return (
    <div className={`mnode grp-node${entering ? ' is-entering' : ''}`} style={{ width: '100%', height: '100%' }}>
      <Handle type="target" position={Position.Left} isConnectable={false} style={HANDLE_STYLE} />
      {expanded ? (
        <div className={`grp grp--open${selectedKey ? ' sel' : ''}`} role="group" aria-label={`${fanOutKey}, ${children.length} tasks`} data-fanout-key={fanOutKey} data-group="open">
          <span className="grp__head">
            {head}
            <button
              ref={closeRef}
              type="button"
              className="grp__close"
              aria-label={`Collapse ${fanOutKey}`}
              title="Collapse"
              onClick={() => {
                onToggle(fanOutKey);
              }}
            >
              <Icon name="chevronUp" />
            </button>
          </span>
          <Matrix data={data} />
        </div>
      ) : (
        <button
          ref={cardRef}
          type="button"
          className={`grp${selectedKey ? ' sel' : ''}`}
          aria-expanded={false}
          aria-label={`${fanOutKey}, ${children.length} tasks: ${groupCountsText(summary.counts)}${marks ? `; ${marks}` : ''}. Show each task.`}
          data-fanout-key={fanOutKey}
          data-group="closed"
          data-state={summary.state}
          onClick={() => {
            onToggle(fanOutKey);
          }}
        >
          <span className="grp__head">
            {head}
            <span className="grp__chev" aria-hidden="true">
              <Icon name="chevronDown" />
            </span>
          </span>
          <StateBar counts={summary.counts} />
          <span className="grp__counts" aria-hidden="true">
            {counts.map((c) => (
              <span key={c.state} className={`s-${c.state}`}>
                <b>{c.count}</b> {c.word}
              </span>
            ))}
          </span>
          {marks && (
            <span className="grp__marks" aria-hidden="true">
              {marks}
            </span>
          )}
        </button>
      )}
      <Handle type="source" position={Position.Right} isConnectable={false} style={HANDLE_STYLE} />
    </div>
  );
});
