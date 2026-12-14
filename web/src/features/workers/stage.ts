import { duration, plural } from '../../domain/format';
import type { WorkersView } from './view';

/** The big card of the Workers view: can anything run my tasks, and how full is it. */

export interface SlotPart {
  kind: 'busy' | 'free' | 'gone' | 'unknown';
  size: number;
}

export interface SlotPill {
  /** The disc in front of the label. */
  kind: 'busy' | 'free' | 'gone' | 'unregistered';
  label: string;
  count: number;
}

export interface StageText {
  headline: string;
  sentence: string;
  /** No registered worker is live: the headline turns red. Never on an old read. */
  red: boolean;
  /** Null when there is no slot to draw. */
  bar: { parts: SlotPart[]; label: string } | null;
  pills: SlotPill[];
}

const nf = new Intl.NumberFormat('en-US');
export const number = (n: number): string => nf.format(n);

/** "4 s ago". The first second counts as one, so the text does not flicker through milliseconds. */
export function ago(millis: number): string {
  return `${duration(Math.max(1000, millis))} ago`;
}

const STALE_SENTENCE = 'Workers may have come or gone since. The ages in the list keep counting.';

/** What happened to the registered workers, all of them gone. */
function silent(lost: number, ended: number): string {
  if (ended > 0) return `${number(lost)} ${lost === 1 ? 'worker' : 'workers'} went silent and ${number(ended)} stopped.`;
  if (lost === 1) return 'The only one went silent.';
  return lost === 2 ? 'Both went silent.' : `All ${number(lost)} went silent.`;
}

/** Why a worker can be alive and not in the list. */
function unseen(counted: boolean): string {
  return counted
    ? 'An older worker that does not report itself shows up only while it runs a task.'
    : 'Running tasks were not counted, so a worker that does not report itself would be missing here.';
}

/** `old`: the headline of a read that is kept after a failed one, after "48 s ago". */
interface Case {
  now: string;
  old: string;
  sentence: string;
  red?: boolean;
  bar: StageText['bar'];
  pills: SlotPill[];
}

function describe({ rows, counts, truncated }: WorkersView, elapsed: number): Case {
  const { slots, busySlots: busy, lostSlots: gone, unregisteredTasks } = counts;
  const { live, unregistered } = counts.byState;
  const { lostWorkers: lost, endedWorkers: ended } = counts;
  const free = slots - busy;

  const gonePart: SlotPart[] = gone > 0 ? [{ kind: 'gone', size: gone }] : [];
  const gonePill: SlotPill[] = gone > 0 ? [{ kind: 'gone', label: 'Gone with lost workers', count: gone }] : [];
  const slotsLabel = `${number(slots)} ${truncated ? 'listed slots' : 'slots'}`;
  const goneLabel = gone > 0 ? `; ${number(gone)} more gone with lost workers` : '';
  const unregisteredPill: SlotPill[] =
    unregisteredTasks > 0 ? [{ kind: 'unregistered', label: 'Tasks on unregistered workers', count: unregisteredTasks }] : [];

  if (live === 0 && unregistered === 0) {
    const nobody = { now: 'No registered worker is live.', old: 'no registered worker was live.', red: true };
    const caveat = unseen(!counts.loadUnknown);
    if (lost === 0) {
      const last = rows[0]?.endedAgoMillis;
      const when = last === null || last === undefined ? '' : ` ${ago(last + elapsed)}`;
      return { ...nobody, sentence: `The last one stopped${when}. Ready tasks wait until a worker is live. ${caveat}`, bar: null, pills: [] };
    }
    return {
      ...nobody,
      sentence: `${silent(lost, ended)} Ready tasks wait until a worker is live, and held ones until their leases end. ${caveat}`,
      bar: gone > 0 ? { parts: gonePart, label: `No slots on live workers; ${number(gone)} gone with lost workers` } : null,
      pills: gonePill,
    };
  }

  if (live === 0) {
    return {
      now: 'Only unregistered workers are running tasks.',
      old: 'only unregistered workers were running tasks.',
      sentence: 'The registry has no entry for them, so how much room is left is unknown.',
      bar: {
        parts: [{ kind: 'unknown', size: Math.max(1, unregisteredTasks) }, ...gonePart],
        label: `${plural(unregisteredTasks, 'task')} on unregistered workers; how many slots they have is unknown${goneLabel}`,
      },
      pills: [...unregisteredPill, ...gonePill],
    };
  }

  if (counts.loadUnknown) {
    return {
      now: `${number(live)} ${live === 1 ? 'worker is' : 'workers are'} live, load unknown.`,
      old: `${number(live)} ${live === 1 ? 'worker was' : 'workers were'} live, load unknown.`,
      sentence: 'The task table did not answer in time, so running tasks were not counted. The next read tries again.',
      bar: { parts: [{ kind: 'unknown', size: slots }], label: `${slotsLabel} on live workers; how many are busy is unknown` },
      pills: [{ kind: 'free', label: 'On live workers', count: slots }],
    };
  }

  const parts: SlotPart[] = [
    { kind: 'busy', size: busy },
    { kind: 'free', size: free },
  ];
  const bar = {
    parts: [...parts.filter((p) => p.size > 0), ...gonePart],
    label: `${number(busy)} of ${slotsLabel} busy, ${number(free)} free${goneLabel}`,
  };
  const pills: SlotPill[] = [
    { kind: 'busy', label: 'Busy', count: busy },
    { kind: 'free', label: 'Free', count: free },
    ...gonePill,
    ...unregisteredPill,
  ];

  if (free === 0) {
    const listed = truncated ? 'listed ' : '';
    return {
      now: `Every ${listed}slot is busy.`,
      old: `every ${listed}slot was busy.`,
      sentence: `Ready tasks wait until ${slots === 1 ? 'the only slot' : `one of the ${number(slots)} slots`} frees. More workers, or more slots on each, shorten the wait.`,
      bar,
      pills,
    };
  }

  const room = `${truncated ? 'at least ' : ''}${number(free)} more ${free === 1 ? 'task' : 'tasks'}`;
  let more = '';
  if (gone > 0) {
    const which = lost === 1 ? 'the lost worker' : `the ${number(lost)} lost workers`;
    more = ` The ${number(gone)} ${gone === 1 ? 'slot' : 'slots'} of ${which} ${gone === 1 ? 'counts' : 'count'} again once ${lost === 1 ? 'it reports' : 'they report'} back.`;
  } else if (live === 1 && lost === 0 && unregistered === 0 && !truncated) {
    more = ' With a single worker, nothing runs while it restarts.';
  }
  return {
    now: `Room for ${room}.`,
    old: `there was room for ${room}.`,
    sentence: `A ready task starts on a worker with a free slot.${more}`,
    bar,
    pills,
  };
}

export function stageText(view: WorkersView, elapsed: number, stale: boolean): StageText {
  const { now, old, sentence, red = false, bar, pills } = describe(view, elapsed);
  return stale
    ? { headline: `${ago(elapsed)} ${old}`, sentence: STALE_SENTENCE, red: false, bar, pills }
    : { headline: now, sentence, red, bar, pills };
}
