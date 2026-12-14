import type { QueryClient } from '@tanstack/react-query';
import { triggerKeys } from '../../api/triggerQueries';
import type { Trigger, TriggerList } from '../../api/triggers';
import type { TriggerChanged, TriggerFired } from '../../events/eventTypes';
import { readAgain, readAgainIfReading, readAgainLater } from '../../events/readAgain';
import { noteArrival } from './arrivals';
import { rememberLiveFiring } from './liveFirings';
import { applyFired, applyFiredToList, prependFiring, removeFromList, type FiringPages } from './triggerView';

/** Slots the detail shows; when a firing uses some up, the detail is read again to refill them. */
const UPCOMING = 5;

/** Routes trigger.fired and trigger.changed into the trigger caches that exist. */
export function dispatchTriggerEvent(client: QueryClient, event: TriggerFired | TriggerChanged) {
  if (event.type === 'trigger.fired') {
    noteArrival(event.firing.id);
    rememberLiveFiring(client, event.firing);
    const seen = { unknown: false };
    client.setQueryData<TriggerList>(triggerKeys.list, (list) => {
      if (!list) return list;
      const result = applyFiredToList(list, event);
      if (!result.known) seen.unknown = true;
      return result.list;
    });
    if (seen.unknown) readAgain(client, triggerKeys.list);
    else readAgainIfReading(client, triggerKeys.list);

    const detail = client.getQueryData<Trigger>(triggerKeys.detail(event.triggerId));
    const next = detail && applyFired(detail, event);
    if (next) client.setQueryData(triggerKeys.detail(event.triggerId), next);
    if (detail && next && detail.upcoming.length >= UPCOMING && next.upcoming.length < UPCOMING) {
      readAgain(client, triggerKeys.detail(event.triggerId));
    } else {
      readAgainIfReading(client, triggerKeys.detail(event.triggerId));
    }
    // The history row is built from the event alone: no refetch.
    client.setQueryData<FiringPages>(triggerKeys.firings(event.triggerId), (data) => data && prependFiring(data, event.firing));
    if (event.firing.runId && client.getQueriesData({ queryKey: triggerKeys.runsAll(event.triggerId) }).length > 0) {
      readAgainLater(client, triggerKeys.runsAll(event.triggerId));
    }
    return;
  }

  if (event.change === 'deleted') {
    client.setQueryData(triggerKeys.deleted(event.triggerId), true);
    client.setQueryData<TriggerList>(triggerKeys.list, (list) => list && removeFromList(list, event.triggerId));
    readAgainIfReading(client, triggerKeys.list);
    return;
  }
  readAgain(client, triggerKeys.list);
  if (client.getQueryState(triggerKeys.detail(event.triggerId))) {
    readAgain(client, triggerKeys.detail(event.triggerId));
  }
}

/** After a reconnect anything may have fired or changed: read every trigger cache again. */
export function resyncTriggers(client: QueryClient) {
  readAgain(client, triggerKeys.list);
  readAgain(client, triggerKeys.details);
  readAgain(client, triggerKeys.firingsAll);
}
