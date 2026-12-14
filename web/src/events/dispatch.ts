import { hashKey, type Query, type QueryClient, type QueryKey } from '@tanstack/react-query';
import { chaosKeys } from '../api/chaos';
import { clusterKeys } from '../api/cluster';
import { keys } from '../api/queries';
import { isRefusal } from '../api/retry';
import { dispatchTenantChanged, schedulingKeys } from '../api/scheduling';
import type { LogLine, Page, RunDetail, RunSummary } from '../api/types';
import { recordRunEvent, recordStreamInjection } from '../features/chaos/journal';
import { cachedRuns, updateJournal } from '../features/chaos/journalStore';
import { updateCluster } from '../features/cluster/clusterStore';
import { applyLeaderChanged } from '../features/cluster/clusterView';
import { dispatchTriggerEvent, resyncTriggers } from '../features/triggers/triggerDispatch';
import type { FlowEvent, RunGraphExtended, RunStateChanged, TaskStateChanged } from './eventTypes';
import {
  applyGraphExtended,
  applyGraphExtendedToList,
  applyRunStateChanged,
  applyRunStateToList,
  applyTaskEvents,
  applyTaskStateToList,
  logLineFromEvent,
  mergeLogLines,
  type TaskEvent,
} from './merge';
import { readAgain, readAgainLater } from './readAgain';

/** Runs with at least this many tasks get their live updates folded in once per animation frame. */
export const LARGE_RUN_TASKS = 200;
/** State changes kept per run for tasks the cache does not hold yet (children before their expansion). */
const MAX_ORPHANS = 2000;

/** A runs list that an event overtook during its read is read again this long after the event, not sooner. */
export const LIST_CATCH_UP_MS = 3000;
/** A run whose read failed is read again after this long. */
export const FAILED_RUN_RETRY_MS = 5000;

type RunEvent = TaskEvent | RunGraphExtended | RunStateChanged;

const nextFrame = (fn: () => void): void => {
  if (typeof requestAnimationFrame === 'function') requestAnimationFrame(fn);
  else setTimeout(fn, 16);
};

/**
 * Routes live events into the React Query cache. Only caches that already exist are touched;
 * a run the list has never seen triggers a (debounced) refetch of the list instead.
 */
export function createDispatcher(client: QueryClient) {
  const cachedLists = (type: 'active' | 'all') =>
    client.getQueryCache().findAll({ queryKey: keys.runsAll, type }) as unknown as Query<Page<RunSummary>>[];
  const isReadingLists = () => client.isFetching({ queryKey: keys.runsAll }) > 0;

  // Runs that changed while a list was being read: that answer may be older than the change and undo
  // it. If a list on screen shows one of them, the lists are read once more. The next read is overtaken
  // as well when the stream is busy, so these reads keep their distance.
  const overtaken = new Set<string>();
  // A first load may also miss a run created during it, and nothing on screen tells: always read again.
  let firstLoadOvertaken = false;
  let catchUp: ReturnType<typeof setTimeout> | null = null;
  const stopCatchUp = () => {
    overtaken.clear();
    firstLoadOvertaken = false;
    if (catchUp) clearTimeout(catchUp);
    catchUp = null;
  };
  const readLists = () => {
    stopCatchUp();
    void client.invalidateQueries({ queryKey: keys.runsAll });
  };
  const catchUpLists = () => {
    catchUp ??= setTimeout(() => {
      catchUp = null;
      if (isReadingLists()) {
        catchUpLists();
        return;
      }
      const shown = cachedLists('active').some((query) => query.state.data?.items.some((r) => overtaken.has(r.id)));
      if (shown || firstLoadOvertaken) readLists();
      else overtaken.clear();
    }, LIST_CATCH_UP_MS);
  };

  let listRefetch: ReturnType<typeof setTimeout> | null = null;
  const refetchLists = () => {
    if (listRefetch) return;
    listRefetch = setTimeout(() => {
      listRefetch = null;
      // Wait for a read on its way rather than restart it, or a busy stream would starve a slow list.
      if (isReadingLists()) refetchLists();
      else readLists();
    }, 250);
  };

  const updateLists = (runId: string, fn: (page: Page<RunSummary>) => { page: Page<RunSummary>; known: boolean }) => {
    for (const query of cachedLists('all')) {
      const page = query.state.data;
      if (!page) continue;
      const result = fn(page);
      const outdated = !result.known || query.state.isInvalidated;
      if (result.page !== page) client.setQueryData(query.queryKey, result.page);
      if (query.isActive()) {
        if (!result.known) refetchLists();
      } else if (outdated && !query.state.isInvalidated) {
        // Not on screen: no read now, but one when it is shown again.
        query.invalidate();
      }
    }
    if (isReadingLists()) {
      overtaken.add(runId);
      if (cachedLists('active').some((query) => query.state.data === undefined)) firstLoadOvertaken = true;
      catchUpLists();
    }
  };

  // A task.state_changed for a task the cached run does not hold (a snapshot read just before a
  // fan-out expanded, its event missed) is kept for when the expansion arrives, and the run is
  // read again once, a moment later, in case it never does.
  const orphans = new Map<string, TaskStateChanged[]>();
  const runRefetch = new Map<string, ReturnType<typeof setTimeout>>();
  const refetchRun = (runId: string, delay = 300) => {
    if (runRefetch.has(runId)) return;
    runRefetch.set(
      runId,
      setTimeout(() => {
        runRefetch.delete(runId);
        orphans.delete(runId);
        void client.invalidateQueries({ queryKey: keys.run(runId) });
      }, delay),
    );
  };
  const keepOrphan = (event: TaskStateChanged) => {
    const list = orphans.get(event.runId) ?? [];
    if (list.length < MAX_ORPHANS) list.push(event);
    orphans.set(event.runId, list);
    refetchRun(event.runId);
  };

  const isReading = (queryKey: QueryKey) => client.getQueryState(queryKey)?.fetchStatus === 'fetching';

  // Events of a run wait while the run is being read, and are folded into the answer. Applied at
  // once they would land on a state with a gap before it (the events between two streams), showing a
  // task running next to a parent that had not ended, or be undone by an answer older than they are.
  // Updates of a large run are also queued, and applied together once per frame.
  const queued = new Map<string, RunEvent[]>();
  let frameScheduled = false;
  const applyGraph = (run: RunDetail, event: RunGraphExtended): RunDetail => {
    const next = applyGraphExtended(run, event);
    const waiting = orphans.get(event.runId);
    if (!waiting) return next;
    orphans.delete(event.runId);
    const left: TaskStateChanged[] = [];
    const applied = applyTaskEvents(next, waiting, (e) => left.push(e));
    if (left.length > 0) orphans.set(event.runId, left);
    return applied;
  };
  /** Folds events into a run in order; neighbouring task events go in together. */
  const applyEvents = (run: RunDetail, events: readonly RunEvent[]): RunDetail => {
    let next = run;
    let batch: TaskEvent[] = [];
    const endBatch = () => {
      if (batch.length > 0) next = applyTaskEvents(next, batch, keepOrphan);
      batch = [];
    };
    for (const event of events) {
      if (event.type === 'task.state_changed' || event.type === 'task.lease_renewed') {
        batch.push(event);
        continue;
      }
      endBatch();
      next = event.type === 'run.graph_extended' ? applyGraph(next, event) : applyRunStateChanged(next, event);
    }
    endBatch();
    return next;
  };
  const applyQueued = (runId: string) => {
    const events = queued.get(runId);
    if (!events) return;
    queued.delete(runId);
    client.setQueryData<RunDetail>(keys.run(runId), (run) => run && applyEvents(run, events));
  };
  const flush = () => {
    frameScheduled = false;
    for (const runId of [...queued.keys()]) if (!isReading(keys.run(runId))) applyQueued(runId);
  };
  const updateRun = (event: RunEvent) => {
    const { runId } = event;
    const waiting = queued.get(runId);
    if (waiting) {
      waiting.push(event);
      return;
    }
    if (isReading(keys.run(runId))) {
      queued.set(runId, [event]);
      return;
    }
    const cached = client.getQueryData<RunDetail>(keys.run(runId));
    if (!cached) return;
    if (cached.tasks.length < LARGE_RUN_TASKS) {
      client.setQueryData<RunDetail>(keys.run(runId), (run) => run && applyEvents(run, [event]));
      return;
    }
    queued.set(runId, [event]);
    if (!frameScheduled) {
      frameScheduled = true;
      nextFrame(flush);
    }
  };

  // Log lines that arrive during the first read of a log, until its answer is there to take them.
  const heldLines = new Map<string, LogLine[]>();
  const addLogLines = (taskId: string, incoming: LogLine[]) => {
    const queryKey = keys.taskLogs(taskId);
    if (client.getQueryData(queryKey)) {
      client.setQueryData<LogLine[]>(queryKey, (lines) => mergeLogLines(lines, incoming));
    } else if (isReading(queryKey)) {
      heldLines.set(hashKey(queryKey), [...(heldLines.get(hashKey(queryKey)) ?? []), ...incoming]);
    }
  };

  // A read is over (answered, failed, abandoned or paused): what waited for it goes on top.
  const stopWatching = client.getQueryCache().subscribe((notice) => {
    if (notice.type !== 'updated') return;
    const { action, query } = notice;
    if (query.state.fetchStatus === 'fetching' || (action.type === 'success' && action.manual)) return;
    const [scope, id] = query.queryKey as readonly unknown[];
    if (scope === keys.runAll[0] && typeof id === 'string') {
      applyQueued(id);
      if (action.type === 'error' && query.state.data !== undefined && !isRefusal(action.error)) {
        // What is shown may have a gap, and folding events in cleared the failure: mark it, and try again.
        void client.invalidateQueries({ queryKey: keys.run(id), exact: true, refetchType: 'none' });
        refetchRun(id, FAILED_RUN_RETRY_MS);
      }
    }
    const lines = heldLines.get(query.queryHash);
    if (lines && typeof id === 'string') {
      heldLines.delete(query.queryHash);
      addLogLines(id, lines);
    }
  });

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
      readAgain(client, keys.run(event.sourceRunId));
      refetchLists();
      return;
    }
    if (event.type !== 'task.log' && event.type !== 'run.graph_extended') {
      updateJournal(client, (journal) => recordRunEvent(journal, event, Date.now()));
    }
    switch (event.type) {
      case 'task.state_changed': {
        updateRun(event);
        updateLists(event.runId, (page) => applyTaskStateToList(page, event));
        if (event.state === 'DEAD' || event.previousState === 'DEAD') {
          readAgainLater(client, keys.dlq);
        }
        if (event.taskId && client.getQueryState(keys.task(event.taskId))) readAgain(client, keys.task(event.taskId));
        break;
      }
      case 'task.lease_renewed':
        updateRun(event);
        break;
      case 'run.graph_extended':
        updateRun(event);
        // Counts of a listed run are read again rather than guessed (see applyGraphExtendedToList).
        if (client.getQueriesData<Page<RunSummary>>({ queryKey: keys.runsAll }).some(([, page]) => page && applyGraphExtendedToList(page, event).refetch)) {
          refetchLists();
        }
        break;
      case 'task.log':
        addLogLines(event.taskId, [logLineFromEvent(event)]);
        break;
      case 'run.state_changed':
        updateRun(event);
        updateLists(event.runId, (page) => applyRunStateToList(page, event));
        break;
    }
  };

  /** After a (re)connect: anything may have happened while the stream was down. */
  const resync = (runId: string | null) => {
    flush();
    orphans.clear();
    stopCatchUp();
    readAgain(client, keys.runsAll);
    readAgain(client, keys.dlq);
    // Other pages show single runs too (the dead letters, a trigger's firings).
    readAgain(client, runId ? keys.run(runId) : keys.runAll);
    readAgain(client, ['task']);
    readAgain(client, ['task-logs']);
    // The stream may now be on another replica, and the leader may have changed meanwhile.
    readAgain(client, clusterKeys.snapshot);
    resyncTriggers(client);
    readAgain(client, schedulingKeys.all);
  };

  const dispose = () => {
    stopWatching();
    stopCatchUp();
    if (listRefetch) clearTimeout(listRefetch);
    for (const timer of runRefetch.values()) clearTimeout(timer);
    runRefetch.clear();
    orphans.clear();
    queued.clear();
    heldLines.clear();
  };

  return { dispatch, resync, dispose };
}
