import { describe, expect, it } from 'vitest';
import { toHistoryEntry, type HistoryEntry } from '../../api/history';
import { entries } from '../../test/replayRun';
import { clampPosition, describeTx, keyAction, outcomeText, parseReplayParam, playDelayMs, positionText, sinceStart } from './describe';
import { emptyTimeline, ingest, txAt } from './timeline';

const timeline = () =>
  ingest(
    emptyTimeline(),
    entries()
      .map((e) => toHistoryEntry(e))
      .filter((e): e is HistoryEntry => e !== null),
    19,
  );

describe('player', () => {
  it('waits the ts gap scaled by the speed, capped at 2 s, never negative', () => {
    expect(playDelayMs('2026-12-09T10:00:00.000Z', '2026-12-09T10:00:01.000Z', 10)).toBe(100);
    expect(playDelayMs('2026-12-09T10:00:00.000Z', '2026-12-09T10:00:01.000Z', 0.5)).toBe(2000);
    expect(playDelayMs('2026-12-09T10:00:00.000Z', '2026-12-09T10:10:00.000Z', 50)).toBe(2000);
    expect(playDelayMs('2026-12-09T10:00:05.000Z', '2026-12-09T10:00:00.000Z', 10)).toBe(0);
    expect(playDelayMs(null, '2026-12-09T10:00:00.000Z', 10)).toBe(0);
  });

  it('maps the keyboard: arrows, Home/End, Space and the task brackets', () => {
    expect(['ArrowLeft', 'ArrowRight', 'Home', 'End', ' ', '[', ']', 'x'].map(keyAction)).toEqual(['prev', 'next', 'first', 'last', 'toggle', 'prevTask', 'nextTask', null]);
  });
});

describe('deep links', () => {
  it('reads ?replay=<tx>; empty or invalid opens the last position', () => {
    expect(parseReplayParam(null)).toBeNull();
    expect(parseReplayParam('')).toBeNull();
    expect(parseReplayParam('abc')).toBeNull();
    expect(parseReplayParam('7')).toBe(7);
    expect(parseReplayParam('0')).toBe(1);
  });

  it('a position beyond the last transaction opens the last one', () => {
    expect(clampPosition(99, 15)).toBe(15);
    expect(clampPosition(0, 15)).toBe(1);
    expect(clampPosition(4, 0)).toBe(0);
  });
});

describe('readout words', () => {
  it('says what ended an attempt', () => {
    expect(outcomeText({ attempt: 2, workerId: 'worker-1', outcome: 'RETRY', failure: 'HANDLER_ERROR' })).toBe('Attempt 2 by worker-1 failed: HANDLER_ERROR, retry scheduled');
    expect(outcomeText({ attempt: 1, workerId: 'w', outcome: 'RELEASED', failure: null })).toBe('Attempt 1 by w released, not counted');
    expect(outcomeText({ attempt: 1, workerId: null, outcome: 'ENDED_UNRECORDED', failure: null })).toBe('Attempt 1 ended, reason not recorded');
    expect(outcomeText({ attempt: 3, workerId: 'w', outcome: 'DEAD', failure: 'LEASE_EXPIRED' })).toBe('Attempt 3 by w failed: LEASE_EXPIRED, no attempts left');
  });

  it('gives the slider a value text and the graph a headline', () => {
    const t = timeline();
    expect(positionText(8, 15, txAt(t, 8))).toBe('change 8 of 15, resize[1] READY');
    expect(positionText(1, 15, txAt(t, 1))).toBe('change 1 of 15, run created with 3 tasks');
    const tx8 = txAt(t, 8);
    const tx3 = txAt(t, 3);
    if (!tx8 || !tx3) throw new Error('fixture');
    expect(describeTx(tx8).headline).toBe('resize[1] failed attempt 1');
    expect(describeTx(tx3).headline).toBe('resize expanded to 3');
  });

  it('measures time from the run start', () => {
    expect(sinceStart('2026-12-09T10:00:01.720Z', '2026-12-09T10:00:00.000Z')).toBe('+1.72 s from run start');
    expect(sinceStart('x', null)).toBeNull();
  });
});
