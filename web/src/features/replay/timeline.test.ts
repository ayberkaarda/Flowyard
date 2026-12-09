import { describe, expect, it } from 'vitest';
import { toHistoryEntry, type HistoryEntry } from '../../api/history';
import { entries } from '../../test/replayRun';
import { emptyFold, foldContextOf } from './fold';
import { CHECKPOINT_EVERY, createFolder, emptyTimeline, ingest, isLocal, lastTx, timelineFrom, trim, txAt } from './timeline';

const all = (): HistoryEntry[] => entries().map((e) => toHistoryEntry(e)).filter((e): e is HistoryEntry => e !== null);
const ctx = foldContextOf([{ key: 'resize', from: 'list' }]);

describe('timeline', () => {
  it('withholds a transaction until its txEnd entry arrives', () => {
    const list = all();
    // Entries 1..3: tx 1, tx 2, and the first half of tx 3 (list SUCCEEDED without its FAN_OUT_EXPANDED).
    const t1 = ingest(emptyTimeline(), list.slice(0, 3), 3);
    expect(lastTx(t1)).toBe(2);
    expect(t1.pending.map((e) => e.seq)).toEqual([3]);
    expect(t1.afterSeq).toBe(3);
    const t2 = ingest(t1, list.slice(3, 4), 4);
    expect(lastTx(t2)).toBe(3);
    expect(txAt(t2, 3)?.entries.map((e) => e.kind)).toEqual(['TASK_STATE', 'FAN_OUT_EXPANDED']);
    expect(t2.pending).toEqual([]);
  });

  it('moves the cursor only to nextAfterSeq and ignores entries it already holds', () => {
    const list = all();
    const t1 = ingest(emptyTimeline(), list.slice(0, 2), 2);
    const again = ingest(t1, list.slice(0, 4), 4);
    expect(lastTx(again)).toBe(3);
    expect(again.entryCount).toBe(4);
    // An empty page keeps the cursor where the server says.
    expect(ingest(again, [], 4).afterSeq).toBe(4);
  });

  it('marks failed attempts and causes for the track', () => {
    const t = ingest(emptyTimeline(), all(), 19);
    expect(t.txs.filter((x) => x.failed).map((x) => x.tx)).toEqual([8]);
    expect(t.txs.some((x) => x.caused)).toBe(false);
  });

  it('starts after a snapshot base and knows which positions it can fold', () => {
    const base = { ...emptyFold(), tx: 7, seq: 7 };
    const t = ingest(timelineFrom(base), all().filter((e) => e.seq > 7), 19);
    expect(t.txs[0]?.tx).toBe(8);
    expect(isLocal(t, 7)).toBe(false);
    expect(isLocal(t, 8)).toBe(true);
    expect(isLocal(t, 15)).toBe(true);
    expect(isLocal(t, 16)).toBe(false);
  });

  it('trims the oldest transactions into the base, never past the position shown', () => {
    const t = ingest(emptyTimeline(), all(), 19);
    const folder = createFolder(t.base, ctx);
    const trimmed = trim(t, folder, 10, 12);
    expect(trimmed.entryCount).toBeLessThanOrEqual(10);
    expect(trimmed.base.tx).toBeGreaterThan(0);
    expect(trimmed.base.tx).toBeLessThan(12);
    const kept = trim(t, folder, 1, 3);
    expect(kept.base.tx).toBe(2);
    expect(CHECKPOINT_EVERY).toBe(100);
  });
});
