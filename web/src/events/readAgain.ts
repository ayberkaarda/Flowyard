import type { QueryClient, QueryKey } from '@tanstack/react-query';

/**
 * Reads the matching queries again, from now. An invalidation replaces a read on its way only when
 * the query already has data; a first load would be joined instead, and its answer may be older than
 * the reason to read again. So first loads are cancelled and sent anew.
 */
export function readAgain(client: QueryClient, queryKey: QueryKey) {
  void client.cancelQueries({ queryKey, type: 'active', predicate: (query) => query.state.data === undefined });
  void client.invalidateQueries({ queryKey });
}

/** After an event: a read on its way may answer with the state from before it, so it is sent anew. */
export function readAgainIfReading(client: QueryClient, queryKey: QueryKey) {
  if (client.isFetching({ queryKey }) > 0) readAgain(client, queryKey);
}
