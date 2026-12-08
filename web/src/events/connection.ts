import { API_BASE } from '../api/client';
import { EVENT_NAMES, parseEvent, type FlowEvent } from './eventTypes';

export function eventsUrl(runId: string | null): string {
  return runId ? `${API_BASE}/events?runId=${encodeURIComponent(runId)}` : `${API_BASE}/events`;
}

export type StreamStatus =
  | { kind: 'connecting' }
  | { kind: 'live' }
  | { kind: 'reconnecting'; retryAt: number | null };

export interface StreamOptions {
  url: string;
  onEvent: (event: FlowEvent) => void;
  /** Called on every (re)connect, after the stream is open: the place to resync from REST. */
  onOpen: () => void;
  onStatus: (status: StreamStatus) => void;
  /** Injected in tests. */
  createSource?: (url: string) => EventSource;
  backoffMs?: readonly number[];
}

/** EventSource.CLOSED, spelled out so the module loads where EventSource does not exist. */
const SOURCE_CLOSED = 2;
const DEFAULT_BACKOFF = [1000, 2000, 3000, 5000, 10000] as const;

/**
 * One EventSource with reconnects. The browser retries dropped connections by itself; when it
 * gives up (the source is CLOSED, e.g. the API answered an error) this schedules a fresh one
 * with a stepped backoff. Every successful open triggers `onOpen` so callers can resync.
 */
export function openEventStream(options: StreamOptions): () => void {
  const create = options.createSource ?? ((url: string) => new EventSource(url));
  const backoff = options.backoffMs ?? DEFAULT_BACKOFF;
  let source: EventSource | null = null;
  let timer: ReturnType<typeof setTimeout> | null = null;
  let failures = 0;
  let stopped = false;

  const connect = () => {
    if (stopped) return;
    const es = create(options.url);
    source = es;
    es.addEventListener('open', () => {
      if (stopped || source !== es) return;
      failures = 0;
      options.onStatus({ kind: 'live' });
      options.onOpen();
    });
    es.addEventListener('error', () => {
      if (stopped || source !== es) return;
      if (es.readyState === SOURCE_CLOSED) {
        es.close();
        const delay = backoff[Math.min(failures, backoff.length - 1)] ?? 5000;
        failures++;
        options.onStatus({ kind: 'reconnecting', retryAt: Date.now() + delay });
        timer = setTimeout(connect, delay);
      } else {
        options.onStatus({ kind: 'reconnecting', retryAt: null });
      }
    });
    // The server lost its database listener for a moment: events may be missing, so refetch.
    es.addEventListener('stream.resync', () => {
      if (stopped || source !== es) return;
      options.onOpen();
    });
    for (const name of EVENT_NAMES) {
      es.addEventListener(name, (message: MessageEvent<string>) => {
        if (stopped || source !== es) return;
        const event = parseEvent(name, message.data);
        if (event) options.onEvent(event);
      });
    }
  };

  options.onStatus({ kind: 'connecting' });
  connect();

  return () => {
    stopped = true;
    if (timer) clearTimeout(timer);
    source?.close();
    source = null;
  };
}
