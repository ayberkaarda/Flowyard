import { describe, expect, it } from 'vitest';
import { toWorkersSnapshot } from '../../api/workers';
import { ago, stageText } from './stage';
import { workersView } from './view';

const w = (workerId: string, state: string, concurrency: number | null, runningTasks: number | null, extra: Record<string, unknown> = {}) => ({ workerId, state, concurrency, runningTasks, ...extra });

const stage = (workers: unknown[], { elapsed = 3000, stale = false, truncated = false } = {}) =>
  stageText(workersView(toWorkersSnapshot({ sampledAt: '2026-12-14T10:00:00Z', truncated, workers }, 0)), elapsed, stale);

const pills = (s: ReturnType<typeof stage>) => s.pills.map((p) => `${p.label} ${String(p.count)}`);
const parts = (s: ReturnType<typeof stage>) => s.bar?.parts.map((p) => `${p.kind} ${String(p.size)}`);

describe('the stage with free slots', () => {
  it('says how many more tasks fit', () => {
    const s = stage([w('a', 'live', 8, 3), w('b', 'live', 4, 0)]);
    expect(s).toMatchObject({ headline: 'Room for 9 more tasks.', sentence: 'A ready task starts on a worker with a free slot.', red: false });
    expect(parts(s)).toEqual(['busy 3', 'free 9']);
    expect(pills(s)).toEqual(['Busy 3', 'Free 9']);
    expect(s.bar?.label).toBe('3 of 12 slots busy, 9 free');
  });

  it('says which slots went with lost workers', () => {
    const one = stage([w('a', 'live', 8, 7), w('b', 'lost', 8, 2)]);
    expect(one.headline).toBe('Room for 1 more task.');
    expect(one.sentence).toContain('The 8 slots of the lost worker count again once it reports back.');
    expect(parts(one)).toEqual(['busy 7', 'free 1', 'gone 8']);
    expect(pills(one)).toEqual(['Busy 7', 'Free 1', 'Gone with lost workers 8']);
    expect(one.bar?.label).toBe('7 of 8 slots busy, 1 free; 8 more gone with lost workers');
    const three = stage([w('a', 'live', 1200, 0), w('b', 'lost', 8, 2), w('c', 'lost', 8, 2), w('d', 'lost', 8, 2)]);
    expect(three.headline).toBe('Room for 1,200 more tasks.');
    expect(three.sentence).toContain('The 24 slots of the 3 lost workers count again once they report back.');
  });

  it('warns of a single worker, unless an unregistered one runs tasks too', () => {
    const warning = 'With a single worker, nothing runs while it restarts.';
    expect(stage([w('a', 'live', 8, 3)]).sentence).toContain(warning);
    const s = stage([w('a', 'live', 8, 3), w('old', 'unregistered', null, 2)]);
    expect(s.sentence).not.toContain(warning);
    expect(pills(s)).toEqual(['Busy 3', 'Free 5', 'Tasks on unregistered workers 2']);
    expect(stage([w('a', 'live', 8, 3)], { truncated: true }).sentence).not.toContain(warning);
  });

  it('speaks of the listed slots when the list was cut', () => {
    const s = stage([w('a', 'live', 8, 3)], { truncated: true });
    expect(s.headline).toBe('Room for at least 5 more tasks.');
    expect(s.bar?.label).toBe('3 of 8 listed slots busy, 5 free');
  });
});

describe('the stage without free slots', () => {
  it('says that every slot is busy', () => {
    const s = stage([w('a', 'live', 8, 9), w('b', 'live', 8, 8)]);
    expect(s.headline).toBe('Every slot is busy.');
    expect(s.sentence).toBe('Ready tasks wait until one of the 16 slots frees. More workers, or more slots on each, shorten the wait.');
    expect(s.red).toBe(false);
    expect(parts(s)).toEqual(['busy 16']);
    expect(pills(s)).toEqual(['Busy 16', 'Free 0']);
    expect(stage([w('a', 'live', 1, 1)]).sentence).toContain('until the only slot frees');
    expect(stage([w('a', 'live', 1, 1)], { truncated: true }).headline).toBe('Every listed slot is busy.');
  });

  it('draws nothing from a guess when the load is unknown', () => {
    const s = stage([w('a', 'live', 8, null), w('b', 'live', 8, null)]);
    expect(s.headline).toBe('2 workers are live, load unknown.');
    expect(parts(s)).toEqual(['unknown 16']);
    expect(pills(s)).toEqual(['On live workers 16']);
    expect(stage([w('a', 'live', 8, null)]).headline).toBe('1 worker is live, load unknown.');
  });
});

describe('the stage with nobody live', () => {
  const caveat = 'An older worker that does not report itself shows up only while it runs a task.';

  it('turns red when every registered worker went silent', () => {
    const s = stage([w('a', 'lost', 8, 2)]);
    expect(s).toMatchObject({ headline: 'No registered worker is live.', red: true });
    expect(s.sentence).toBe(`The only one went silent. Ready tasks wait until a worker is live, and held ones until their leases end. ${caveat}`);
    expect(parts(s)).toEqual(['gone 8']);
    expect(pills(s)).toEqual(['Gone with lost workers 8']);
    expect(stage([w('a', 'lost', 8, 0), w('b', 'lost', 8, 0)]).sentence).toMatch(/^Both went silent\./);
    expect(stage(['a', 'b', 'c'].map((id) => w(id, 'lost', 8, 0))).sentence).toMatch(/^All 3 went silent\./);
  });

  it('takes the processes of one id as one worker, and names the ones that stopped', () => {
    const s = stage([w('a', 'lost', 8, 2, { startedAt: '2026-12-14T09:00:00Z' }), w('a', 'lost', 8, 2, { startedAt: '2026-12-14T09:10:00Z' })]);
    expect(s.sentence).toMatch(/^The only one went silent\./);
    expect(parts(s)).toEqual(['gone 8']);
    expect(stage([w('a', 'lost', 8, 2), w('b', 'ended', 8, 0), w('c', 'ended', 8, 0)]).sentence).toMatch(/^1 worker went silent and 2 stopped\./);
  });

  it('says when the last worker stopped', () => {
    const s = stage([w('a', 'ended', 8, 0, { endedAt: '2026-12-14T09:50:00Z' }), w('b', 'ended', 8, 0, { endedAt: '2026-12-14T09:55:57Z' })]);
    expect(s).toMatchObject({ headline: 'No registered worker is live.', red: true, bar: null, pills: [] });
    expect(s.sentence).toBe(`The last one stopped 4 min 06 s ago. Ready tasks wait until a worker is live. ${caveat}`);
  });

  it('does not vouch for unregistered workers when the running tasks were not counted', () => {
    expect(stage([w('a', 'lost', 8, null)]).sentence).toContain(
      'Running tasks were not counted, so a worker that does not report itself would be missing here.',
    );
  });

  it('does not know the room when only unregistered workers run tasks', () => {
    const s = stage([w('old', 'unregistered', null, 2), w('a', 'lost', 8, 0)]);
    expect(s).toMatchObject({ headline: 'Only unregistered workers are running tasks.', red: false });
    expect(parts(s)).toEqual(['unknown 2', 'gone 8']);
    expect(pills(s)).toEqual(['Tasks on unregistered workers 2', 'Gone with lost workers 8']);
  });
});

describe('the stage after a failed read', () => {
  it('speaks in the past and loses its red', () => {
    const old = (workers: unknown[]) => stage(workers, { elapsed: 48_000, stale: true });
    expect(old([w('a', 'live', 8, 3)])).toMatchObject({
      headline: '48 s ago there was room for 5 more tasks.',
      sentence: 'Workers may have come or gone since. The ages in the list keep counting.',
    });
    expect(old([w('a', 'live', 8, 8)]).headline).toBe('48 s ago every slot was busy.');
    expect(old([w('a', 'lost', 8, 8)])).toMatchObject({ headline: '48 s ago no registered worker was live.', red: false });
    expect(old([w('a', 'live', 8, null)]).headline).toBe('48 s ago 1 worker was live, load unknown.');
    expect(old([w('a', 'unregistered', null, 1)]).headline).toBe('48 s ago only unregistered workers were running tasks.');
  });
});

it('an age starts at one second', () => {
  expect(ago(0)).toBe('1 s ago');
  expect(ago(72_000)).toBe('1 min 12 s ago');
});
