import { useQueryClient } from '@tanstack/react-query';
import { useEffect, useState, type ReactNode } from 'react';
import { fetchEventTicket } from '../api/tickets';
import { eventsUrl, openEventStream, type StreamStatus } from './connection';
import { createDispatcher } from './dispatch';
import { StreamStatusContext } from './streamContext';

/**
 * Keeps one live connection open for the current view: filtered to a run on its detail page,
 * unfiltered everywhere else. Events go straight into the query cache; nothing polls.
 */
export function EventStream({ runId, children }: { runId: string | null; children: ReactNode }) {
  const client = useQueryClient();
  const [status, setStatus] = useState<StreamStatus>({ kind: 'connecting' });

  useEffect(() => {
    if (typeof EventSource === 'undefined') return undefined;
    const dispatcher = createDispatcher(client);
    const close = openEventStream({
      // A fresh single-use ticket before every (re)connect; the token never enters a URL.
      resolveUrl: async () => eventsUrl((await fetchEventTicket()).ticket, runId),
      onEvent: dispatcher.dispatch,
      onOpen: () => {
        dispatcher.resync(runId);
      },
      onStatus: setStatus,
    });
    return () => {
      close();
      dispatcher.dispose();
    };
  }, [client, runId]);

  return <StreamStatusContext.Provider value={status}>{children}</StreamStatusContext.Provider>;
}
