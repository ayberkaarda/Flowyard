import { hashKey, type QueryClient, type QueryKey } from '@tanstack/react-query';

/**
 * Reads the matching queries again, from now. An invalidation replaces a read on its way only when
 * the query already has data; a first load would be joined instead, and its answer may be older than
 * the reason to read again. So first loads are cancelled and sent anew. Not for events that can come
 * faster than a read takes: they would keep the first load from ever arriving (see readAgainLater).
 */
export function readAgain(client: QueryClient, queryKey: QueryKey) {
  void client.cancelQueries({ queryKey, type: 'active', predicate: (query) => query.state.data === undefined });
  void client.invalidateQueries({ queryKey });
}

const LATER_MS = 250;
const waiting = new WeakMap<QueryClient, Set<string>>();

/** Reads the matching queries again in a moment, once for a burst of events, and never restarts a read on its way. */
export function readAgainLater(client: QueryClient, queryKey: QueryKey) {
  const pending = waiting.get(client) ?? new Set<string>();
  waiting.set(client, pending);
  const hash = hashKey(queryKey);
  if (pending.has(hash)) return;
  pending.add(hash);
  setTimeout(() => {
    pending.delete(hash);
    if (client.isFetching({ queryKey }) > 0) readAgainLater(client, queryKey);
    else void client.invalidateQueries({ queryKey });
  }, LATER_MS);
}

/** After an event: a read on its way may answer with the state from before it, so another one follows it. */
export function readAgainIfReading(client: QueryClient, queryKey: QueryKey) {
  if (client.isFetching({ queryKey }) > 0) readAgainLater(client, queryKey);
}
