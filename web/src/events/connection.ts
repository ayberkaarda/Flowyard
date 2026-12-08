import { API_BASE } from '../api/client';
import { EVENT_NAMES, parseEvent, type FlowEvent } from './eventTypes';

/** The stream URL for one connection. The ticket is single use: never reuse a URL. */
export function eventsUrl(ticket: string, runId: string | null): string {
  const query = new URLSearchParams({ ticket });
  if (runId) query.set('runId', runId);
  return `${API_BASE}/events?${query.toString()}`;
}

export type StreamStatus =
  | { kind: 'connecting' }
  | { kind: 'live' }
  | { kind: 'reconnecting'; retryAt: number | null };

export interface StreamOptions {
  /**
   * Builds the URL for the next connection. Called before every (re)connect, so each one gets
   * a fresh single-use ticket. A rejection counts as a failed attempt and is retried.
   */
  resolveUrl: () => Promise<string>;
  onEvent: (event: FlowEvent) => void;
  /** Called on every (re)connect, after the stream is open: the place to resync from REST. */
  onOpen: () => void;
  onStatus: (status: StreamStatus) => void;
  /** Injected in tests. */
  createSource?: (url: string) => EventSource;
  backoffMs?: readonly number[];
  /** Delay before the first quiet retry after a live stream drops. */
  quickRetryMs?: number;
}

const DEFAULT_BACKOFF = [1000, 2000, 3000, 5000, 10000] as const;

/**
 * One EventSource with reconnects. The browser's own retry would replay the same URL, and its
 * ticket is already spent, so on any error this closes the source and opens a new one with a
 * new ticket: once quietly right after a live stream drops, then with a stepped backoff that
 * the status reports. Every successful open triggers `onOpen` so callers can resync.
 */
export function openEventStream(options: StreamOptions): () => void {
  const create = options.createSource ?? ((url: string) => new EventSource(url));
  const backoff = options.backoffMs ?? DEFAULT_BACKOFF;
  const quickRetry = options.quickRetryMs ?? 250;
  let source: EventSource | null = null;
  let timer: ReturnType<typeof setTimeout> | null = null;
  let failures = 0;
  let wasLive = false;
  let stopped = false;
  let generation = 0;

  const scheduleRetry = () => {
    if (stopped) return;
    if (wasLive) {
      // A live stream dropped (an API restart, a proxy timeout): try again at once, quietly.
      wasLive = false;
      options.onStatus({ kind: 'reconnecting', retryAt: null });
      timer = setTimeout(connect, quickRetry);
      return;
    }
    const delay = backoff[Math.min(failures, backoff.length - 1)] ?? 5000;
    failures++;
    options.onStatus({ kind: 'reconnecting', retryAt: Date.now() + delay });
    timer = setTimeout(connect, delay);
  };

  const attach = (es: EventSource) => {
    source = es;
    es.addEventListener('open', () => {
      if (stopped || source !== es) return;
      failures = 0;
      wasLive = true;
      options.onStatus({ kind: 'live' });
      options.onOpen();
    });
    es.addEventListener('error', () => {
      if (stopped || source !== es) return;
      es.close();
      source = null;
      scheduleRetry();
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

  function connect() {
    timer = null;
    if (stopped) return;
    const mine = ++generation;
    options.resolveUrl().then(
      (url) => {
        if (stopped || mine !== generation) return;
        attach(create(url));
      },
      () => {
        if (stopped || mine !== generation) return;
        scheduleRetry();
      },
    );
  }

  options.onStatus({ kind: 'connecting' });
  connect();

  return () => {
    stopped = true;
    if (timer) clearTimeout(timer);
    source?.close();
    source = null;
  };
}
