import type { QueryClient } from '@tanstack/react-query';
import { chaosKeys } from '../api/chaos';
import { keys } from '../api/queries';
import type { LogLine, Page, RunDetail, RunSummary } from '../api/types';
import { recordRunEvent, recordStreamInjection } from '../features/chaos/journal';
import { cachedRuns, updateJournal } from '../features/chaos/journalStore';
import type { FlowEvent } from './eventTypes';
import {
  applyLeaseRenewed,
  applyRunStateChanged,
  applyRunStateToList,
  applyTaskStateChanged,
  applyTaskStateToList,
  logLineFromEvent,
  mergeLogLines,
} from './merge';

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

  const dispatch = (event: FlowEvent) => {
    // The chaos timeline keeps its own copy of what happened after an injection, before the
    // caches below move on (the task a killed worker held must be read as it was).
    if (event.type === 'chaos.injected') {
      updateJournal(client, (journal) => recordStreamInjection(journal, event, cachedRuns(client)));
      void client.invalidateQueries({ queryKey: chaosKeys.status });
      return;
    }
    if (event.type !== 'task.log') updateJournal(client, (journal) => recordRunEvent(journal, event, Date.now()));
    switch (event.type) {
      case 'task.state_changed': {
        client.setQueryData<RunDetail>(keys.run(event.runId), (run) => run && applyTaskStateChanged(run, event));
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
        client.setQueryData<RunDetail>(keys.run(event.runId), (run) => run && applyLeaseRenewed(run, event));
        break;
      case 'task.log':
        client.setQueryData<LogLine[]>(keys.taskLogs(event.taskId), (lines) =>
          lines ? mergeLogLines(lines, [logLineFromEvent(event)]) : lines,
        );
        break;
      case 'run.state_changed':
        client.setQueryData<RunDetail>(keys.run(event.runId), (run) => run && applyRunStateChanged(run, event));
        updateLists((page) => applyRunStateToList(page, event));
        break;
    }
  };

  /** After a (re)connect: anything may have happened while the stream was down. */
  const resync = (runId: string | null) => {
    void client.invalidateQueries({ queryKey: keys.runsAll });
    void client.invalidateQueries({ queryKey: keys.dlq });
    if (runId) void client.invalidateQueries({ queryKey: keys.run(runId) });
    void client.invalidateQueries({ queryKey: ['task'] });
    void client.invalidateQueries({ queryKey: ['task-logs'] });
  };

  const dispose = () => {
    if (listRefetch) clearTimeout(listRefetch);
  };

  return { dispatch, resync, dispose };
}
