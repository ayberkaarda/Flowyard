import { describe, expect, it } from 'vitest';
import type { RunDetail } from '../../api/types';
import { applyGraphExtended, applyTaskStateChanged } from '../../events/merge';
import { afterExpansion, at, beforeExpansion, graphExtended, RUN_ID } from '../../test/fanOutRun';
import {
  buildGraphView,
  fanInProgress,
  fanOutNodeId,
  graphShape,
  GROUP_H,
  GROUP_W,
  INLINE_MAX,
  matrixColumns,
  nodeOfTask,
  nodeSize,
  summarizeChildren,
} from './graphView';
import { COLUMN_STEP, DISC, layoutGraph, PAD_X } from './layout';

const NONE = new Set<string>();
const viewOf = (run: RunDetail, expanded: ReadonlySet<string> = NONE) =>
  buildGraphView({ tasks: run.tasks, edges: run.edges, fanOuts: run.fanOuts, expanded });

function layoutOf(run: RunDetail, expanded: ReadonlySet<string> = NONE) {
  const view = viewOf(run, expanded);
  return layoutGraph(
    view.nodes.map((n) => ({ id: n.id, ...nodeSize(n), slot: n.slot })),
    view.edges,
    view.inline,
  );
}

const edgesOf = (run: RunDetail, expanded: ReadonlySet<string> = NONE) => viewOf(run, expanded).edges.map((e) => `${e.source}>${e.target}:${e.kind}`);

describe('graph view', () => {
  it('draws one dashed placeholder before the fan-out expands, between source and join', () => {
    const view = viewOf(beforeExpansion());
    expect(view.nodes.map((n) => `${n.kind}:${n.id}`)).toEqual(['task:list', 'placeholder:fanout:resize', 'task:collect', 'task:publish']);
    expect(view.nodes[1]).toMatchObject({ status: 'waiting' });
    expect(edgesOf(beforeExpansion())).toEqual(['collect>publish:waiting', 'list>fanout:resize:waiting', 'fanout:resize>collect:waiting']);
  });

  it('never draws the structural edge source -> join', () => {
    for (const run of [beforeExpansion(), afterExpansion(3), afterExpansion(40)]) {
      expect(viewOf(run).edges.some((e) => e.source === 'list' && e.target === 'collect')).toBe(false);
    }
  });

  it('shows the placeholder blocked when the source is dead, upstream failed or cancelled', () => {
    for (const state of ['DEAD', 'UPSTREAM_FAILED', 'CANCELLED']) {
      expect(viewOf(beforeExpansion(state)).nodes[1]).toMatchObject({ kind: 'placeholder', status: 'blocked' });
    }
  });

  it('keeps a done placeholder for an expansion with no items', () => {
    const run = applyGraphExtended(beforeExpansion('SUCCEEDED'), graphExtended(0));
    expect(viewOf(run).nodes[1]).toMatchObject({ kind: 'placeholder', status: 'empty' });
    expect(edgesOf(run)).toContain('fanout:resize>collect:done');
  });

  it('draws up to eight children as stops in index order, and more as one group', () => {
    const small = viewOf(afterExpansion(INLINE_MAX));
    expect(small.nodes.filter((n) => n.kind === 'task')).toHaveLength(INLINE_MAX + 3);
    expect(small.inline).toEqual([Array.from({ length: INLINE_MAX }, (_, i) => `resize[${String(i)}]`)]);

    const large = viewOf(afterExpansion(INLINE_MAX + 1));
    expect(large.nodes.map((n) => n.id)).toEqual(['list', fanOutNodeId('resize'), 'collect', 'publish']);
    const group = large.nodes[1];
    expect(group?.kind === 'group' && group.children.map((c) => c.fanOut?.index)).toEqual([0, 1, 2, 3, 4, 5, 6, 7, 8]);
    expect(large.edges.map((e) => `${e.source}>${e.target}`)).toEqual(['list>fanout:resize', 'fanout:resize>collect', 'collect>publish']);
  });

  it('draws group edges active while any child runs and done when all succeeded', () => {
    const running = afterExpansion(12, 'RUNNING');
    expect(edgesOf(running)).toEqual(['list>fanout:resize:active', 'fanout:resize>collect:waiting', 'collect>publish:waiting']);
    expect(edgesOf(afterExpansion(12, 'SUCCEEDED'))).toContain('fanout:resize>collect:done');
  });

  it('sizes a collapsed group as a card and an open one as a dot matrix', () => {
    const closed = viewOf(afterExpansion(200)).nodes[1];
    const open = viewOf(afterExpansion(200), new Set(['resize'])).nodes[1];
    if (!closed || !open) throw new Error('no group');
    expect(nodeSize(closed)).toEqual({ width: GROUP_W, height: GROUP_H });
    expect(matrixColumns(200)).toBe(16);
    expect(nodeSize(open)).toEqual({ width: 16 * 16 + 28, height: 28 + 28 + 12 + 13 * 16 });
    expect(matrixColumns(1000)).toBe(36);
  });

  it('summarizes a group by its most urgent child', () => {
    const run = afterExpansion(10);
    const tasks = run.tasks.map((t) => (t.key === 'resize[4]' ? { ...t, state: 'DEAD' as const } : t.key === 'resize[5]' ? { ...t, state: 'RUNNING' as const } : t));
    const summary = summarizeChildren(tasks.filter((t) => t.fanOut), Date.parse(at(3)));
    expect(summary).toMatchObject({ state: 'dead', total: 10, counts: { dead: 1, running: 1, ready: 8 } });
  });

  it('finds the group a child is drawn in', () => {
    const view = viewOf(afterExpansion(20));
    expect(nodeOfTask(view, 'resize[7]')?.id).toBe(fanOutNodeId('resize'));
    expect(nodeOfTask(view, 'collect')?.id).toBe('collect');
  });

  it('counts how many children a join has in', () => {
    const run = applyTaskStateChanged(afterExpansion(3), {
      type: 'task.state_changed',
      runId: RUN_ID,
      taskId: 'b1',
      taskKey: 'resize[1]',
      state: 'SUCCEEDED',
      previousState: 'RUNNING',
      attempt: 1,
      workerId: null,
      leaseUntil: null,
      availableAt: null,
      error: null,
      ts: at(9),
    });
    expect(fanInProgress(run.tasks, run.fanOuts).get('collect')).toEqual({ done: 1, total: 3, waitingFor: [] });
    expect(fanInProgress(beforeExpansion().tasks, beforeExpansion().fanOuts).get('collect')).toEqual({ done: 0, total: 0, waitingFor: ['resize'] });
  });

  it('works for a snapshot without a fanOuts entry, from the children alone', () => {
    const run = { ...afterExpansion(3), fanOuts: [] };
    const view = viewOf(run);
    expect(view.inline).toHaveLength(1);
    expect(view.nodes.map((n) => n.id)).toContain('resize[2]');
  });
});

describe('layout stability', () => {
  const columnsOf = (run: RunDetail, expanded: ReadonlySet<string> = NONE) => {
    const layout = layoutOf(run, expanded);
    return Object.fromEntries(['list', 'collect', 'publish'].map((k) => [k, layout.ranks.get(k)]));
  };

  it('keeps every other stop in its column when the fan-out expands, inline or as a group', () => {
    const before = columnsOf(beforeExpansion());
    expect(before).toEqual({ list: 0, collect: 2, publish: 3 });
    expect(columnsOf(afterExpansion(6))).toEqual(before);
    expect(columnsOf(afterExpansion(200))).toEqual(before);
    expect(columnsOf(afterExpansion(200), new Set(['resize']))).toEqual(before);
  });

  it('leaves pixel positions unchanged when inline children replace the placeholder', () => {
    const before = layoutOf(beforeExpansion());
    const after = layoutOf(afterExpansion(6));
    for (const key of ['list', 'collect', 'publish']) expect(after.centers.get(key)?.x).toBe(before.centers.get(key)?.x);
    for (let i = 0; i < 6; i++) expect(after.centers.get(`resize[${String(i)}]`)?.x).toBe(before.centers.get(fanOutNodeId('resize'))?.x);
  });

  it('reserves a group-wide column for a fan-out that may exceed eight items, so expansion never moves a stop sideways', () => {
    const before = layoutOf(beforeExpansion());
    for (const after of [layoutOf(afterExpansion(200)), layoutOf(afterExpansion(6))]) {
      for (const key of ['list', 'collect', 'publish']) expect(after.centers.get(key)?.x).toBe(before.centers.get(key)?.x);
    }
    const group = layoutOf(afterExpansion(200)).centers.get(fanOutNodeId('resize'));
    expect(group?.x).toBe(before.centers.get(fanOutNodeId('resize'))?.x);
    const collect = before.centers.get('collect');
    if (!group || !collect) throw new Error('missing');
    expect(collect.x - (group.x + GROUP_W / 2)).toBeGreaterThanOrEqual(COLUMN_STEP / 2);
    expect(group.x - GROUP_W / 2).toBeGreaterThan(PAD_X + DISC / 2);
  });

  it('keeps the 145 px grid for a fan-out capped at eight items', () => {
    const small = (run: RunDetail): RunDetail => ({ ...run, fanOuts: run.fanOuts.map((f) => ({ ...f, maxItems: INLINE_MAX })) });
    const before = layoutOf(small(beforeExpansion()));
    const after = layoutOf(small(afterExpansion(6)));
    expect(before.centers.get('collect')?.x).toBe(PAD_X + 2 * COLUMN_STEP);
    expect(after.centers.get('collect')?.x).toBe(PAD_X + 2 * COLUMN_STEP);
  });

  it('lets only the user opening a dot matrix widen its column; columns (ranks) stay', () => {
    const closed = layoutOf(afterExpansion(1000));
    const open = layoutOf(afterExpansion(1000), new Set(['resize']));
    expect(open.ranks.get('collect')).toBe(closed.ranks.get('collect'));
    expect(open.centers.get('list')?.x).toBe(closed.centers.get('list')?.x);
    expect(open.centers.get('collect')?.x ?? 0).toBeGreaterThan(closed.centers.get('collect')?.x ?? 0);
  });

  it('stacks inline children top to bottom by index without overlap', () => {
    const layout = layoutOf(afterExpansion(6));
    const ys = Array.from({ length: 6 }, (_, i) => layout.centers.get(`resize[${String(i)}]`)?.y ?? NaN);
    for (let i = 1; i < ys.length; i++) expect((ys[i] ?? 0) - (ys[i - 1] ?? 0)).toBeGreaterThanOrEqual(DISC);
  });

  it('does not re-run the layout when children change state', () => {
    const view = viewOf(afterExpansion(6));
    const later = viewOf(afterExpansion(6, 'SUCCEEDED'));
    expect(graphShape(later)).toBe(graphShape(view));
    expect(graphShape(viewOf(afterExpansion(200, 'RUNNING')))).toBe(graphShape(viewOf(afterExpansion(200))));
    expect(graphShape(viewOf(afterExpansion(200), new Set(['resize'])))).not.toBe(graphShape(viewOf(afterExpansion(200))));
  });
});
