import type { HistoryEntry } from '../../api/history';
import { applyTransaction, cloneFold, emptyFold, type Fold, type FoldContext } from './fold';

/** One position of the scrubber: a whole, complete transaction. */
export interface Tx {
  tx: number;
  entries: HistoryEntry[];
  /** `ts` of its last entry. */
  ts: string;
  /** `seq` of its last entry. */
  seq: number;
  /** An attempt failed in it (a retry or a task that died). */
  failed: boolean;
  /** Some entry names a cause (reaper, cancel, requeue...). */
  caused: boolean;
}

/**
 * What the client holds of a history: a base fold (the run after `base.tx`, 0 when loaded from the
 * start), the complete transactions after it in order, and the entries of a transaction it has
 * only partly received. `afterSeq` is the cursor: always the last `nextAfterSeq` the server gave.
 */
export interface Timeline {
  base: Fold;
  txs: Tx[];
  pending: HistoryEntry[];
  afterSeq: number;
  /** Entries held in `txs` and `pending`. */
  entryCount: number;
}

export function emptyTimeline(): Timeline {
  return { base: emptyFold(), txs: [], pending: [], afterSeq: 0, entryCount: 0 };
}

/** A timeline that starts after a snapshot of transaction `base.tx`, whose last entry is `base.seq`. */
export function timelineFrom(base: Fold): Timeline {
  return { base, txs: [], pending: [], afterSeq: base.seq, entryCount: 0 };
}

function toTx(entries: HistoryEntry[]): Tx {
  const last = entries[entries.length - 1];
  return {
    tx: last?.tx ?? 0,
    entries,
    ts: last?.ts ?? '',
    seq: last?.seq ?? 0,
    failed: entries.some(
      (e) => e.kind === 'TASK_STATE' && (e.data.attemptEnded?.outcome === 'RETRY' || e.data.attemptEnded?.outcome === 'DEAD'),
    ),
    caused: entries.some((e) => e.cause !== null),
  };
}

/**
 * Takes in one page (no gap). Entries at or below the cursor are ignored; the cursor moves to
 * `nextAfterSeq` and nowhere else. A transaction becomes a position only once its `txEnd` entry
 * and everything before it has arrived; the rest waits in `pending`.
 */
export function ingest(timeline: Timeline, entries: readonly HistoryEntry[], nextAfterSeq: number): Timeline {
  const fresh = entries.filter((e) => e.seq > timeline.afterSeq);
  const held = [...timeline.pending, ...fresh];
  let lastEnd = -1;
  for (let i = held.length - 1; i >= 0; i--) {
    if (held[i]?.txEnd) {
      lastEnd = i;
      break;
    }
  }
  const txs = timeline.txs.slice();
  let next = lastTx(timeline) + 1;
  let group: HistoryEntry[] = [];
  for (let i = 0; i <= lastEnd; i++) {
    const entry = held[i];
    if (!entry) continue;
    group.push(entry);
    if (entry.txEnd) {
      // The server stores whole transactions and numbers them without holes; anything else is
      // not certified by this txEnd and is never shown as a state.
      if (group.every((e) => e.tx === entry.tx) && entry.tx === next) {
        txs.push(toTx(group));
        next += 1;
      }
      group = [];
    }
  }
  const pending = held.slice(lastEnd + 1);
  return {
    base: timeline.base,
    txs,
    pending,
    afterSeq: Math.max(timeline.afterSeq, nextAfterSeq),
    entryCount: txs.reduce((n, t) => n + t.entries.length, 0) + pending.length,
  };
}

/** The last complete transaction held (the base's when none after it). */
export function lastTx(timeline: Timeline): number {
  return timeline.base.tx + timeline.txs.length;
}

/** Whether position `p` can be folded from what is held. */
export function isLocal(timeline: Timeline, p: number): boolean {
  return p > timeline.base.tx && p <= lastTx(timeline);
}

export function txAt(timeline: Timeline, p: number): Tx | undefined {
  return timeline.txs[p - timeline.base.tx - 1];
}

/** The first transaction after `after` held in `timeline` that changes the task (by id or key). */
export function nextChangeIn(timeline: Timeline, key: string, taskId: string | null, after: number): number | null {
  for (const tx of timeline.txs) {
    if (tx.tx <= after) continue;
    for (const e of tx.entries) {
      if (e.kind === 'TASK_STATE' && ((taskId && e.taskId === taskId) || e.taskKey === key)) return tx.tx;
      if (e.kind === 'FAN_OUT_EXPANDED' && e.data.tasks.some((c) => c.key === key)) return tx.tx;
    }
  }
  return null;
}

/**
 * The previous change of a task before position `p`: its last change as of `p - 1`. Exact even
 * when that change lies before the window, since the base fold carries `lastChangeTx`.
 */
export function prevChangeOf(folder: Folder, timeline: Timeline, key: string, p: number): number | null {
  if (p <= 1 || p - 1 < timeline.base.tx || p - 1 > lastTx(timeline)) return null;
  return folder.at(timeline, p - 1).tasks.get(key)?.lastChangeTx ?? null;
}

/** Every 100 transactions a fold is kept, so a jump folds at most 99 transactions. */
export const CHECKPOINT_EVERY = 100;

/**
 * Folds positions of one timeline, remembering checkpoints. Valid for a base and the
 * transactions after it; transactions appended later reuse the checkpoints.
 */
/** Checkpoints together hold at most this many task slots (records themselves are shared). */
export const CHECKPOINT_SLOTS = 400_000;

export interface Folder {
  base: Fold;
  ctx: FoldContext;
  at: (timeline: Timeline, p: number) => Fold;
  /** Checkpoints held now. */
  checkpoints: () => number;
}

export function createFolder(base: Fold, ctx: FoldContext, slots = CHECKPOINT_SLOTS): Folder {
  const checkpoints = new Map<number, Fold>();
  const keep = (t: number, fold: Fold) => {
    checkpoints.set(t, cloneFold(fold));
    // Bounded by memory: a run with many tasks keeps fewer checkpoints, dropping the farthest.
    const cap = Math.max(2, Math.floor(slots / Math.max(1, fold.tasks.size)));
    while (checkpoints.size > cap) {
      let far = t;
      for (const c of checkpoints.keys()) if (Math.abs(c - t) > Math.abs(far - t)) far = c;
      checkpoints.delete(far);
    }
  };
  const at = (timeline: Timeline, p: number): Fold => {
    if (p <= base.tx) return base;
    const end = Math.min(p, lastTx(timeline));
    let from = base.tx;
    for (let c = end - (end % CHECKPOINT_EVERY); c > base.tx; c -= CHECKPOINT_EVERY) {
      if (checkpoints.has(c)) {
        from = c;
        break;
      }
    }
    const fold = cloneFold(from === base.tx ? base : (checkpoints.get(from) ?? base));
    for (let t = from + 1; t <= end; t++) {
      const tx = txAt(timeline, t);
      if (!tx) break;
      applyTransaction(fold, tx.entries, ctx);
      if (t % CHECKPOINT_EVERY === 0 && !checkpoints.has(t)) keep(t, fold);
    }
    return fold;
  };
  return { base, ctx, at, checkpoints: () => checkpoints.size };
}

/**
 * Keeps a long-followed timeline bounded: drops whole transactions from the front, folding them
 * into a new base, until at most `max` entries remain (never past `keepFrom`, the position shown).
 */
export function trim(timeline: Timeline, folder: Folder, max: number, keepFrom: number): Timeline {
  if (timeline.entryCount <= max) return timeline;
  let drop = 0;
  let count = timeline.entryCount;
  while (count > max && drop < timeline.txs.length) {
    const tx = timeline.txs[drop];
    if (!tx || tx.tx >= keepFrom) break;
    count -= tx.entries.length;
    drop += 1;
  }
  if (drop === 0) return timeline;
  const base = folder.at(timeline, timeline.base.tx + drop);
  return { base, txs: timeline.txs.slice(drop), pending: timeline.pending, afterSeq: timeline.afterSeq, entryCount: count };
}
