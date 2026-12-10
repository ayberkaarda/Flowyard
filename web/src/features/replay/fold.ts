import type { HistoryEntry, HistorySnapshot } from '../../api/history';
import type { RunDetail, RunEdge, RunFanOut, RunTask } from '../../api/types';
import type { TaskState } from '../../domain/taskState';

/**
 * The run as of one position of its history (ADR 0009, "Folding rule"): start from RUN_CREATED,
 * add fan-out children at FAN_OUT_EXPANDED, copy state, attempt, worker and error of every
 * TASK_STATE onto its task, take the run state from RUN_CREATED and RUN_STATE. Applied one whole
 * transaction at a time; the same rule as the server's snapshot endpoint.
 */

export interface FoldTask {
  taskId: string;
  key: string;
  state: TaskState;
  attempt: number;
  workerId: string | null;
  error: string | null;
  fanOut: { key: string; index: number } | null;
  copiedFromTaskId: string | null;
  /** Transaction that created the row (1 for rows created with the run). */
  createdTx: number;
  /** Transaction of the row's last recorded change. */
  lastChangeTx: number;
}

export interface FoldFanOut {
  expanded: boolean;
  count: number | null;
}

export interface Fold {
  /** The last transaction folded in (0: nothing yet). */
  tx: number;
  /** The last entry folded in. */
  seq: number;
  /** `ts` of the last entry folded in. */
  ts: string | null;
  runState: string | null;
  /** `ts` of RUN_CREATED, when folded from the start. */
  createdTs: string | null;
  /** Tasks by key, in creation order. */
  tasks: Map<string, FoldTask>;
  /** Task id to key, for entries that only name the id. */
  ids: Map<string, string>;
  fanOuts: Map<string, FoldFanOut>;
}

/** What the fold needs from the definition: which fan-outs each source task expands. */
export interface FoldContext {
  fanOutsBySource: ReadonlyMap<string, readonly string[]>;
}

export const EMPTY_CONTEXT: FoldContext = { fanOutsBySource: new Map() };

export function foldContextOf(fanOuts: readonly Pick<RunFanOut, 'key' | 'from'>[]): FoldContext {
  const bySource = new Map<string, string[]>();
  for (const f of fanOuts) {
    if (!f.from) continue;
    const list = bySource.get(f.from) ?? [];
    list.push(f.key);
    bySource.set(f.from, list);
  }
  return { fanOutsBySource: bySource };
}

export function emptyFold(): Fold {
  return { tx: 0, seq: 0, ts: null, runState: null, createdTs: null, tasks: new Map(), ids: new Map(), fanOuts: new Map() };
}

/**
 * A copy whose maps can change without touching `fold`. Task and fan-out records are shared:
 * folding replaces a record instead of changing it, so a copy costs one map slot per task.
 */
export function cloneFold(fold: Fold): Fold {
  return { ...fold, tasks: new Map(fold.tasks), ids: new Map(fold.ids), fanOuts: new Map(fold.fanOuts) };
}

function addTask(fold: Fold, task: FoldTask): void {
  fold.tasks.set(task.key, task);
  if (task.taskId) fold.ids.set(task.taskId, task.key);
}

function taskOf(fold: Fold, entry: HistoryEntry): FoldTask | undefined {
  const byId = entry.taskId ? fold.ids.get(entry.taskId) : undefined;
  const key = byId ?? entry.taskKey ?? undefined;
  return key === undefined ? undefined : fold.tasks.get(key);
}

/** Applies one entry in place. Use `applyTransaction` from outside: positions are whole transactions. */
function applyEntry(fold: Fold, entry: HistoryEntry, ctx: FoldContext): void {
  switch (entry.kind) {
    case 'RUN_CREATED': {
      fold.runState = entry.data.state;
      fold.createdTs = entry.ts;
      const childCounts = new Map<string, number>();
      for (const t of entry.data.tasks) {
        addTask(fold, {
          taskId: t.taskId,
          key: t.key,
          state: t.state,
          attempt: 0,
          workerId: null,
          error: null,
          fanOut: t.fanOut,
          copiedFromTaskId: t.copiedFromTaskId,
          createdTx: entry.tx,
          lastChangeTx: entry.tx,
        });
        if (t.fanOut) childCounts.set(t.fanOut.key, (childCounts.get(t.fanOut.key) ?? 0) + 1);
      }
      // A source created as succeeded (copied by a re-run) has already expanded its fan-outs.
      for (const t of entry.data.tasks) {
        if (t.state !== 'SUCCEEDED') continue;
        for (const key of ctx.fanOutsBySource.get(t.key) ?? []) fold.fanOuts.set(key, { expanded: true, count: childCounts.get(key) ?? 0 });
      }
      break;
    }
    case 'RUN_STATE':
      fold.runState = entry.data.state;
      break;
    case 'TASK_STATE': {
      let task = taskOf(fold, entry);
      if (!task) {
        // A change for a row the fold has not seen: create it rather than lose the change.
        const key = entry.taskKey ?? entry.taskId ?? `task-${String(entry.seq)}`;
        task = {
          taskId: entry.taskId ?? '',
          key,
          state: entry.data.state,
          attempt: 0,
          workerId: null,
          error: null,
          fanOut: null,
          copiedFromTaskId: null,
          createdTx: entry.tx,
          lastChangeTx: entry.tx,
        };
        addTask(fold, task);
      }
      // Records are replaced, never changed: checkpoints share the ones a transaction left alone.
      task = { ...task, state: entry.data.state, attempt: entry.data.attempt, workerId: entry.data.workerId, error: entry.data.error, lastChangeTx: entry.tx };
      fold.tasks.set(task.key, task);
      // A source that succeeds has expanded every fan-out it feeds; one with no
      // FAN_OUT_EXPANDED in this transaction expanded to zero children.
      if (entry.data.state === 'SUCCEEDED') {
        for (const key of ctx.fanOutsBySource.get(task.key) ?? []) {
          if (!fold.fanOuts.get(key)?.expanded) fold.fanOuts.set(key, { expanded: true, count: 0 });
        }
      }
      break;
    }
    case 'FAN_OUT_EXPANDED': {
      fold.fanOuts.set(entry.data.fanOut, { expanded: true, count: entry.data.count });
      for (const child of entry.data.tasks) {
        const existing = fold.tasks.get(child.key);
        if (existing) continue;
        addTask(fold, {
          taskId: child.taskId,
          key: child.key,
          state: 'READY',
          attempt: 0,
          workerId: null,
          error: null,
          fanOut: { key: entry.data.fanOut, index: child.index },
          copiedFromTaskId: null,
          createdTx: entry.tx,
          lastChangeTx: entry.tx,
        });
      }
      break;
    }
  }
}

/** Folds one whole transaction into `fold` (mutated). */
export function applyTransaction(fold: Fold, entries: readonly HistoryEntry[], ctx: FoldContext): Fold {
  for (const entry of entries) applyEntry(fold, entry, ctx);
  const last = entries[entries.length - 1];
  if (last) {
    fold.tx = last.tx;
    fold.seq = last.seq;
    fold.ts = last.ts;
  }
  return fold;
}

/** A fold from the server's snapshot of transaction N (used for jumps in histories too long to load). */
export function foldFromSnapshot(snapshot: HistorySnapshot): Fold {
  const fold = emptyFold();
  fold.tx = snapshot.tx;
  fold.seq = snapshot.seq;
  fold.ts = snapshot.ts || null;
  fold.runState = snapshot.runState;
  for (const t of snapshot.tasks) {
    addTask(fold, {
      taskId: t.id,
      key: t.key,
      state: t.state,
      attempt: t.attempt,
      workerId: t.workerId,
      error: t.error,
      fanOut: t.fanOut,
      copiedFromTaskId: t.copiedFromTaskId,
      createdTx: t.createdTx,
      lastChangeTx: t.lastChangeTx,
    });
  }
  for (const f of snapshot.fanOuts) fold.fanOuts.set(f.key, { expanded: f.expanded, count: f.count });
  return fold;
}

/** The keys of the tasks a transaction changed or created. */
export function changedKeys(entries: readonly HistoryEntry[], fold?: Fold): Set<string> {
  const out = new Set<string>();
  for (const e of entries) {
    if (e.kind === 'TASK_STATE') {
      const key = (e.taskId && fold?.ids.get(e.taskId)) || e.taskKey;
      if (key) out.add(key);
    } else if (e.kind === 'FAN_OUT_EXPANDED') {
      for (const c of e.data.tasks) out.add(c.key);
    }
  }
  return out;
}

/** The graph's inputs at a position: tasks shaped like the live view's, edges and fan-outs as of then. */
export function graphAt(fold: Fold, run: RunDetail): { tasks: RunTask[]; edges: RunEdge[]; fanOuts: RunFanOut[] } {
  const live = new Map(run.tasks.map((t, i) => [t.key, { task: t, index: i }]));
  const sourceRun = run.rerun?.sourceRunId ?? '';
  const tasks = [...fold.tasks.values()]
    .map((t, i) => ({ t, order: live.get(t.key)?.index ?? run.tasks.length + i }))
    .sort((a, b) => a.order - b.order)
    .map(({ t }): RunTask => {
      const liveTask = live.get(t.key)?.task;
      return {
        id: t.taskId || liveTask?.id || t.key,
        key: t.key,
        handler: liveTask?.handler ?? '',
        state: t.state,
        attempt: t.attempt,
        maxAttempts: liveTask?.maxAttempts ?? 1,
        workerId: t.workerId,
        leaseUntil: null,
        // Lease and backoff values are readout only (never part of a snapshot): a position looks
        // the same whether it was folded here or reached by a snapshot.
        availableAt: null,
        error: t.error,
        idempotencyKey: null,
        createdAt: null,
        updatedAt: null,
        startedAt: null,
        finishedAt: null,
        leaseRenewedAt: null,
        fanOut: t.fanOut,
        copiedFrom: t.copiedFromTaskId ? { runId: liveTask?.copiedFrom?.runId ?? sourceRun, taskId: t.copiedFromTaskId } : null,
      };
    });
  const edges = run.edges.filter((e) => fold.tasks.has(e.parent) && fold.tasks.has(e.child));
  const fanOuts = run.fanOuts.map((f): RunFanOut => {
    const at = fold.fanOuts.get(f.key);
    return { ...f, expanded: at?.expanded ?? false, count: at?.expanded ? (at.count ?? 0) : null };
  });
  return { tasks, edges, fanOuts };
}
