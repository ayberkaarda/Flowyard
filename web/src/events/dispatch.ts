import type { QueryClient } from '@tanstack/react-query';
import { chaosKeys } from '../api/chaos';
import { clusterKeys } from '../api/cluster';
import { keys } from '../api/queries';
import { dispatchTenantChanged, schedulingKeys } from '../api/scheduling';
import type { LogLine, Page, RunDetail, RunSummary } from '../api/types';
import { recordRunEvent, recordStreamInjection } from '../features/chaos/journal';
import { cachedRuns, updateJournal } from '../features/chaos/journalStore';
import { updateCluster } from '../features/cluster/clusterStore';
import { applyLeaderChanged } from '../features/cluster/clusterView';
import { dispatchTriggerEvent, resyncTriggers } from '../features/triggers/triggerDispatch';
import type { FlowEvent, TaskStateChanged } from './eventTypes';
import {
  applyGraphExtended,
  applyGraphExtendedToList,
  applyLeaseRenewed,
  applyRunStateChanged,
  applyRunStateToList,
  applyTaskStateChanged,
  applyTaskStateToList,
  hasTask,
  logLineFromEvent,
  mergeLogLines,
} from './merge';

/** Runs with at least this many tasks get their live updates folded in once per animation frame. */
export const LARGE_RUN_TASKS = 200;
/** State changes kept per run for tasks the cache does not hold yet (children before their expansion). */
const MAX_ORPHANS = 2000;

type RunUpdate = (run: RunDetail) => RunDetail;

const nextFrame = (fn: () => void): void => {
  if (typeof requestAnimationFrame === 'function') requestAnimationFrame(fn);
  else setTimeout(fn, 16);
};

/**
 * Routes live events into the React Query cache. Only caches that already exist are touched;
 * a run the list has never seen triggers a (debounced) refetch of the list instead.
 */
export function createDispatcher(client: QueryClient) {
  let listRefetch: ReturnType<typeof setTimeout> | null = null;
  const refetchLists = () => {
    if (listRefetch) return;
    listRefetch = setTimeout(() => {
      listRefetch = null;
      void client.invalidateQueries({ queryKey: keys.runsAll });
    }, 250);
  };

  const updateLists = (fn: (page: Page<RunSummary>) => { page: Page<RunSummary>; known: boolean }) => {
    const seen = { unknown: false };
    client.setQueriesData<Page<RunSummary>>({ queryKey: keys.runsAll }, (page) => {
      if (!page) return page;
      const result = fn(page);
      if (!result.known) seen.unknown = true;
      return result.page;
    });
    if (seen.unknown) refetchLists();
  };

  // A task.state_changed for a task the cached run does not hold (a snapshot read just before a
  // fan-out expanded, its event missed) is kept for when the expansion arrives, and the run is
  // read again once, a moment later, in case it never does.
  const orphans = new Map<string, TaskStateChanged[]>();
  const runRefetch = new Map<string, ReturnType<typeof setTimeout>>();
  const refetchRun = (runId: string) => {
    if (runRefetch.has(runId)) return;
    runRefetch.set(
      runId,
      setTimeout(() => {
        runRefetch.delete(runId);
        orphans.delete(runId);
        void client.invalidateQueries({ queryKey: keys.run(runId) });
      }, 300),
    );
  };
  const keepOrphan = (event: TaskStateChanged) => {
    const list = orphans.get(event.runId) ?? [];
    if (list.length < MAX_ORPHANS) list.push(event);
    orphans.set(event.runId, list);
    refetchRun(event.runId);
  };

  // Updates of a large run are queued and applied together once per frame; small runs apply at once.
  const queued = new Map<string, RunUpdate[]>();
  let frameScheduled = false;
  const flush = () => {
    frameScheduled = false;
    const batches = [...queued.entries()];
    queued.clear();
    for (const [runId, updates] of batches) {
      client.setQueryData<RunDetail>(keys.run(runId), (run) => run && updates.reduce((r, update) => update(r), run));
    }
  };
  const updateRun = (runId: string, update: RunUpdate) => {
    const waiting = queued.get(runId);
    if (waiting) {
      waiting.push(update);
      return;
    }
    const cached = client.getQueryData<RunDetail>(keys.run(runId));
    if (!cached) return;
    if (cached.tasks.length < LARGE_RUN_TASKS) {
      client.setQueryData<RunDetail>(keys.run(runId), (run) => run && update(run));
      return;
    }
    queued.set(runId, [update]);
    if (!frameScheduled) {
      frameScheduled = true;
      nextFrame(flush);
    }
  };

  const dispatch = (event: FlowEvent) => {
    // A new control-plane term: fold it in at once, then read the replica list again.
    if (event.type === 'leader.changed') {
      const now = Date.now();
      updateCluster(client, (state) => {
        const view = applyLeaderChanged(state.view, event, now);
        return view === state.view ? state : { ...state, view };
      });
      void client.invalidateQueries({ queryKey: clusterKeys.snapshot });
      return;
    }
    // A weight applies at once in the scheduling caches; the next poll brings the shares.
    if (event.type === 'tenant.changed') {
      dispatchTenantChanged(client, event);
      return;
    }
    if (event.type === 'trigger.fired' || event.type === 'trigger.changed') {
      dispatchTriggerEvent(client, event);
      return;
    }
    // The chaos timeline keeps its own copy of what happened after an injection, before the
    // caches below move on (the task a killed worker held must be read as it was).
    if (event.type === 'chaos.injected') {
      updateJournal(client, (journal) => recordStreamInjection(journal, event, cachedRuns(client)));
      void client.invalidateQueries({ queryKey: chaosKeys.status });
      return;
    }
    // A re-run: the source's page lists its re-runs, and the lists gain a run.
    if (event.type === 'run.rerun_created') {
      void client.invalidateQueries({ queryKey: keys.run(event.sourceRunId) });
      refetchLists();
      return;
    }
    if (event.type !== 'task.log' && event.type !== 'run.graph_extended') {
      updateJournal(client, (journal) => recordRunEvent(journal, event, Date.now()));
    }
    switch (event.type) {
      case 'task.state_changed': {
        updateRun(event.runId, (run) => {
          if (!hasTask(run, event.taskId, event.taskKey)) {
            keepOrphan(event);
            return run;
          }
          return applyTaskStateChanged(run, event);
        });
        updateLists((page) => applyTaskStateToList(page, event));
        if (event.state === 'DEAD' || event.previousState === 'DEAD') {
          void client.invalidateQueries({ queryKey: keys.dlq });
        }
        if (event.taskId && client.getQueryData(keys.task(event.taskId))) {
          void client.invalidateQueries({ queryKey: keys.task(event.taskId) });
        }
        break;
      }
      case 'task.lease_renewed':
        updateRun(event.runId, (run) => applyLeaseRenewed(run, event));
        break;
      case 'run.graph_extended':
        updateRun(event.runId, (run) => {
          let next = applyGraphExtended(run, event);
          const waiting = orphans.get(event.runId);
          if (waiting) {
            const left = waiting.filter((e) => !hasTask(next, e.taskId, e.taskKey));
            for (const e of waiting) if (hasTask(next, e.taskId, e.taskKey)) next = applyTaskStateChanged(next, e);
            if (left.length > 0) orphans.set(event.runId, left);
            else orphans.delete(event.runId);
          }
          return next;
        });
        // Counts of a listed run are read again rather than guessed (see applyGraphExtendedToList).
        if (client.getQueriesData<Page<RunSummary>>({ queryKey: keys.runsAll }).some(([, page]) => page && applyGraphExtendedToList(page, event).refetch)) {
          refetchLists();
        }
        break;
      case 'task.log':
        client.setQueryData<LogLine[]>(keys.taskLogs(event.taskId), (lines) =>
          lines ? mergeLogLines(lines, [logLineFromEvent(event)]) : lines,
        );
        break;
      case 'run.state_changed':
        updateRun(event.runId, (run) => applyRunStateChanged(run, event));
        updateLists((page) => applyRunStateToList(page, event));
        break;
    }
  };

  /** After a (re)connect: anything may have happened while the stream was down. */
  const resync = (runId: string | null) => {
    flush();
    orphans.clear();
    void client.invalidateQueries({ queryKey: keys.runsAll });
    void client.invalidateQueries({ queryKey: keys.dlq });
    if (runId) void client.invalidateQueries({ queryKey: keys.run(runId) });
    void client.invalidateQueries({ queryKey: ['task'] });
    void client.invalidateQueries({ queryKey: ['task-logs'] });
    // The stream may now be on another replica, and the leader may have changed meanwhile.
    void client.invalidateQueries({ queryKey: clusterKeys.snapshot });
    resyncTriggers(client);
    void client.invalidateQueries({ queryKey: schedulingKeys.all });
  };

  const dispose = () => {
    if (listRefetch) clearTimeout(listRefetch);
    for (const timer of runRefetch.values()) clearTimeout(timer);
    runRefetch.clear();
    orphans.clear();
    queued.clear();
  };

  return { dispatch, resync, dispose };
}
