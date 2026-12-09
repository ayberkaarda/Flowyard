import { describe, expect, it } from 'vitest';
import { toHistoryEntry, toHistorySnapshot, type HistoryEntry } from '../../api/history';
import { toRunDetail } from '../../api/normalize';
import { entries, runBody, TXS } from '../../test/replayRun';
import { applyTransaction, changedKeys, emptyFold, foldContextOf, foldFromSnapshot, graphAt, type Fold } from './fold';
import { createFolder, emptyTimeline, ingest } from './timeline';

const ctx = foldContextOf([{ key: 'resize', from: 'list' }]);
const all = (): HistoryEntry[] => entries().map((e) => toHistoryEntry(e)).filter((e): e is HistoryEntry => e !== null);

function foldTo(p: number, list = all()): Fold {
  const fold = emptyFold();
  for (let tx = 1; tx <= p; tx++) applyTransaction(fold, list.filter((e) => e.tx === tx), ctx);
  return fold;
}

const states = (fold: Fold) => Object.fromEntries([...fold.tasks.values()].map((t) => [t.key, t.state]));

describe('fold by transaction', () => {
  it('starts from RUN_CREATED: roots ready, the rest pending, the fan-out not expanded', () => {
    const fold = foldTo(1);
    expect(states(fold)).toEqual({ list: 'READY', collect: 'PENDING', publish: 'PENDING' });
    expect(fold.runState).toBe('RUNNING');
    expect(fold.fanOuts.get('resize')).toBeUndefined();
    expect(fold.tx).toBe(1);
  });

  it('adds the children in the transaction of FAN_OUT_EXPANDED, where the source already succeeded', () => {
    expect(foldTo(2).tasks.has('resize[0]')).toBe(false);
    const fold = foldTo(3);
    expect(states(fold)).toMatchObject({ list: 'SUCCEEDED', 'resize[0]': 'READY', 'resize[1]': 'READY', 'resize[2]': 'READY' });
    expect(fold.fanOuts.get('resize')).toEqual({ expanded: true, count: 3 });
    expect(fold.tasks.get('resize[2]')).toMatchObject({ createdTx: 3, fanOut: { key: 'resize', index: 2 } });
  });

  it('copies state, attempt, worker and error of each change; a retry keeps its error', () => {
    const fold = foldTo(8);
    expect(fold.tasks.get('resize[1]')).toMatchObject({ state: 'READY', attempt: 1, workerId: null, error: 'ValueError: image 7f3a.png has zero width', lastChangeTx: 8 });
    const after = foldTo(10);
    expect(after.tasks.get('resize[1]')).toMatchObject({ state: 'RUNNING', attempt: 2, workerId: 'worker-1' });
  });

  it('the fold of every entry equals the rows of the finished run', () => {
    const fold = foldTo(TXS.length);
    const run = toRunDetail(runBody());
    expect(fold.runState).toBe(run.state);
    for (const row of run.tasks) expect(fold.tasks.get(row.key)).toMatchObject({ state: row.state, attempt: row.attempt });
    expect(fold.tasks.size).toBe(run.tasks.length);
  });

  it('a source that succeeds without FAN_OUT_EXPANDED expanded to zero children', () => {
    const list = all().filter((e) => e.kind !== 'FAN_OUT_EXPANDED' && e.tx <= 3);
    const fold = emptyFold();
    applyTransaction(fold, list.filter((e) => e.tx === 1), ctx);
    applyTransaction(fold, list.filter((e) => e.tx === 2), ctx);
    applyTransaction(fold, list.filter((e) => e.tx === 3), ctx);
    expect(fold.fanOuts.get('resize')).toEqual({ expanded: true, count: 0 });
  });

  it('copied rows of a re-run start succeeded and a copied source counts its copied children', () => {
    const created = toHistoryEntry({
      seq: 1,
      tx: 1,
      txEnd: true,
      kind: 'RUN_CREATED',
      ts: '2026-12-09T10:20:01.000Z',
      cause: null,
      taskId: null,
      taskKey: null,
      data: {
        state: 'RUNNING',
        workflow: { id: 'w1', name: 'thumbnails', version: 1 },
        origin: { kind: 'RERUN', sourceRunId: 's', fromTaskKey: 'collect' },
        tasks: [
          { taskId: 'n1', key: 'list', state: 'SUCCEEDED', fanOut: null, copiedFromTaskId: 'a1' },
          { taskId: 'n2', key: 'resize[0]', state: 'SUCCEEDED', fanOut: { key: 'resize', index: 0 }, copiedFromTaskId: 'b0' },
          { taskId: 'n3', key: 'resize[1]', state: 'READY', fanOut: { key: 'resize', index: 1 }, copiedFromTaskId: null },
          { taskId: 'n4', key: 'collect', state: 'PENDING', fanOut: null, copiedFromTaskId: null },
        ],
      },
    });
    if (!created) throw new Error('fixture');
    const fold = applyTransaction(emptyFold(), [created], ctx);
    expect(fold.tasks.get('list')).toMatchObject({ state: 'SUCCEEDED', copiedFromTaskId: 'a1', attempt: 0 });
    expect(fold.fanOuts.get('resize')).toEqual({ expanded: true, count: 2 });
  });

  it('creates a task it has not seen rather than losing its change', () => {
    const fold = foldTo(1);
    const stray = toHistoryEntry({ ...entries()[1], tx: 2, seq: 2, taskId: 'zz', taskKey: 'mystery' });
    if (!stray) throw new Error('fixture');
    applyTransaction(fold, [stray], ctx);
    expect(fold.tasks.get('mystery')).toMatchObject({ state: 'RUNNING', createdTx: 2 });
  });

  it('a snapshot folds to the same tasks as the entries', () => {
    const fold = foldTo(8);
    const snapshot = toHistorySnapshot({
      runId: 'r',
      tx: 8,
      seq: 9,
      ts: fold.ts,
      runState: 'RUNNING',
      workflow: { id: 'w1', name: 'thumbnails', version: 1 },
      tasks: [...fold.tasks.values()].map((t) => ({ id: t.taskId, key: t.key, state: t.state, attempt: t.attempt, workerId: t.workerId, error: t.error, fanOut: t.fanOut, copiedFromTaskId: null, createdTx: t.createdTx, lastChangeTx: t.lastChangeTx })),
      edges: [],
      fanOuts: [{ key: 'resize', expanded: true, count: 3 }],
    });
    const from = foldFromSnapshot(snapshot);
    expect(states(from)).toEqual(states(fold));
    expect(from.tx).toBe(8);
    expect(from.seq).toBe(9);
  });

  it('marks the tasks a transaction changed, children of an expansion included', () => {
    const list = all();
    expect([...changedKeys(list.filter((e) => e.tx === 3))].sort()).toEqual(['list', 'resize[0]', 'resize[1]', 'resize[2]']);
    expect([...changedKeys(list.filter((e) => e.tx === 1))]).toEqual([]);
  });

  it('shapes the graph at a position: only existing tasks and edges, fan-out as of then', () => {
    const run = toRunDetail(runBody());
    const before = graphAt(foldTo(2), run);
    expect(before.tasks.map((t) => t.key)).toEqual(['list', 'collect', 'publish']);
    expect(before.fanOuts[0]).toMatchObject({ key: 'resize', expanded: false, count: null });
    expect(before.edges.every((e) => e.parent !== 'resize[0]' && e.child !== 'resize[0]')).toBe(true);
    const after = graphAt(foldTo(3), run);
    expect(after.tasks.map((t) => t.key)).toEqual(['list', 'resize[0]', 'resize[1]', 'resize[2]', 'collect', 'publish']);
    expect(after.fanOuts[0]).toMatchObject({ expanded: true, count: 3 });
  });

  it('a folder with checkpoints gives the same fold as folding from the start', () => {
    const timeline = ingest(emptyTimeline(), all(), 19);
    const folder = createFolder(timeline.base, ctx);
    for (const p of [15, 3, 8, 1, 15]) expect(states(folder.at(timeline, p))).toEqual(states(foldTo(p)));
  });
});
