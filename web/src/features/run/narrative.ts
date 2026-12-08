import type { RunDetail } from '../../api/types';
import { duration, plural } from '../../domain/format';
import { displayStateOf } from '../../domain/taskState';

export interface Narrative {
  headline: string;
  body: string;
}

/**
 * The editorial line above the graph: says in plain words what the run is doing right now,
 * picking the single most important fact (a dead task beats a retry beats progress).
 */
export function runNarrative(run: RunDetail, now: number): Narrative {
  const total = run.tasks.length;
  const succeeded = run.tasks.filter((t) => t.state === 'SUCCEEDED').length;
  const dead = run.tasks.filter((t) => t.state === 'DEAD');
  const blocked = run.tasks.filter((t) => t.state === 'UPSTREAM_FAILED').length;
  const retrying = run.tasks.filter((t) => displayStateOf(t, now) === 'retry');
  const running = run.tasks.filter((t) => t.state === 'RUNNING');
  const retries = run.tasks.reduce((sum, t) => sum + Math.max(0, t.attempt - 1), 0);
  const started = Date.parse(run.createdAt);
  const finished = run.finishedAt ? Date.parse(run.finishedAt) : NaN;
  const took = Number.isFinite(finished) && Number.isFinite(started) ? duration(finished - started) : null;

  if (run.state === 'SUCCEEDED') {
    const retryNote = retries > 0 ? `, after ${plural(retries, 'retry', 'retries')} along the way` : '';
    return {
      headline: 'Every task landed.',
      body: `${plural(total, 'task')} succeeded${took ? ` in ${took}` : ''}${retryNote}. Each result was written once, under a valid lease.`,
    };
  }
  const first = dead[0];
  if (first) {
    const others = dead.length > 1 ? ` ${plural(dead.length - 1, 'other task')} also failed.` : '';
    return {
      headline: `${first.key} ran out of attempts.`,
      body: `It failed ${first.attempt} of ${first.maxAttempts} attempts and moved to dead letters${
        blocked ? `; ${plural(blocked, 'downstream task')} wait${blocked === 1 ? 's' : ''} behind it` : ''
      }.${others} Requeue it from Dead letters to carry on.`,
    };
  }
  if (run.state === 'CANCELLED') {
    return { headline: 'This run was cancelled.', body: `${succeeded} of ${total} tasks had finished when it stopped.` };
  }
  const retry = retrying[0];
  if (retry) {
    return {
      headline: `${retry.key} stumbled. The run kept going.`,
      body: `Attempt ${retry.attempt} of ${retry.maxAttempts} failed or lost its lease, so the task went back to the queue with a backoff. Tasks that don't depend on it carry on meanwhile.`,
    };
  }
  if (running.length > 0) {
    const left = total - succeeded;
    return {
      headline: `${plural(running.length, 'task')} running, ${left} to go.`,
      body: 'A task starts as soon as every task it depends on has succeeded. Stops update live from the event stream.',
    };
  }
  if (succeeded === 0) {
    return { headline: 'Waiting for a worker.', body: 'The first tasks are ready; any worker with a free slot can claim them.' };
  }
  return {
    headline: `${succeeded} of ${total} done.`,
    body: 'The next tasks are queued and will be claimed by the next free worker.',
  };
}
