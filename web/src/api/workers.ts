import { useQuery } from '@tanstack/react-query';
import { workerConnection, type WorkerConnection } from '../domain/worker';
import { ApiError, apiGet } from './client';
import { arr, obj } from './normalize';

export type WorkerState = 'live' | 'lost' | 'ended' | 'unregistered';

/** One worker process as GET /workers lists it. Fields the registry does not know are null. */
export interface WorkerEntry {
  workerId: string;
  /** From the table, never from the worker. Derived from the id when an older answer lacks it. */
  connection: WorkerConnection;
  /** An untrusted label for remote workers. */
  kind: string | null;
  version: string | null;
  credential: string | null;
  state: WorkerState;
  duplicateId: boolean;
  concurrency: number | null;
  /** Null when the count was given up (a stall) or the worker is not registered. */
  runningTasks: number | null;
  /** At most the first 50 names in sorted order. */
  handlers: string[];
  /** How many handlers the worker has, the ones left out of `handlers` included. */
  handlerCount: number;
  startedAt: string | null;
  lastSeenAt: string | null;
  /** How old the last report was when the API answered. */
  lastSeenAgoMillis: number | null;
  expiresAfterMillis: number | null;
  endedAt: string | null;
}

export interface WorkersSnapshot {
  sampledAt: string | null;
  /** The API cut the list at one of its caps; live workers come first. */
  truncated: boolean;
  workers: WorkerEntry[];
  /** Client clock (ms) when the answer arrived: ages are counted from here. */
  receivedAt: number;
}

export const workerKeys = {
  snapshot: ['workers'] as const,
};

/** The Workers view looks every 5 s; the run detail reads once and lets the answer go stale after 30 s. */
export const WORKERS_POLL_MS = 5000;
export const WORKERS_STALE_MS = 30_000;
/** A read is given up after this long. */
export const WORKERS_TIMEOUT_MS = 10_000;
/** How often an API without the endpoint is asked again: it may be upgraded while the page is open. */
export const WORKERS_RETRY_MS = 60_000;

const STATES: readonly WorkerState[] = ['live', 'lost', 'ended', 'unregistered'];

const str = (v: unknown): string | null => (typeof v === 'string' && v !== '' ? v : null);
const count = (v: unknown): number | null => (typeof v === 'number' && Number.isInteger(v) && v >= 0 ? v : null);
const millis = (v: unknown): number | null => (typeof v === 'number' && Number.isFinite(v) && v >= 0 ? v : null);

function toWorkerEntry(raw: unknown): WorkerEntry | null {
  const o = obj(raw);
  const workerId = str(o.workerId);
  if (!workerId) return null;
  // A state this build does not know is not shown as live.
  const state = STATES.find((s) => s === o.state) ?? 'lost';
  const connection: WorkerConnection = o.connection === 'database' || o.connection === 'worker-api' ? o.connection : workerConnection(workerId);
  const concurrency = count(o.concurrency);
  const handlers = arr(o.handlers).filter((h): h is string => typeof h === 'string' && h !== '');
  return {
    workerId,
    connection,
    kind: str(o.kind),
    version: str(o.version),
    credential: str(o.credential),
    state,
    duplicateId: o.duplicateId === true,
    concurrency: concurrency !== null && concurrency > 0 ? concurrency : null,
    runningTasks: count(o.runningTasks),
    handlers,
    handlerCount: Math.max(handlers.length, count(o.handlerCount) ?? 0),
    startedAt: str(o.startedAt),
    lastSeenAt: str(o.lastSeenAt),
    lastSeenAgoMillis: millis(o.lastSeenAgoMillis),
    expiresAfterMillis: millis(o.expiresAfterMillis),
    endedAt: str(o.endedAt),
  };
}

/** Tolerant of rows, not of an answer without a list: "no workers" must come from the API, not from a broken body. */
export function toWorkersSnapshot(raw: unknown, receivedAt: number = Date.now()): WorkersSnapshot {
  const o = obj(raw);
  if (!Array.isArray(o.workers)) throw new Error('The API answered without a list of workers.');
  return {
    sampledAt: str(o.sampledAt),
    truncated: o.truncated === true,
    workers: arr(o.workers)
      .map(toWorkerEntry)
      .filter((w): w is WorkerEntry => w !== null),
    receivedAt,
  };
}

/**
 * One read of /workers, given up after 10 s: an API that waits for its database holds the answer back for longer, and
 * the polls would wait with it. `null` means this API has no such endpoint (an older build).
 */
export async function fetchWorkers(signal?: AbortSignal): Promise<WorkersSnapshot | null> {
  const read = new AbortController();
  const stop = () => {
    read.abort();
  };
  const late = new Error(`The API did not answer within ${WORKERS_TIMEOUT_MS / 1000} s.`);
  const timer = setTimeout(() => {
    read.abort(late);
  }, WORKERS_TIMEOUT_MS);
  signal?.addEventListener('abort', stop);
  try {
    const raw = await apiGet('/workers', read.signal);
    return toWorkersSnapshot(raw, Date.now());
  } catch (error) {
    if (read.signal.reason === late) throw late;
    if (error instanceof ApiError && error.status === 404) return null;
    throw error;
  } finally {
    clearTimeout(timer);
    signal?.removeEventListener('abort', stop);
  }
}

/**
 * A 404 beside a list that was good a moment ago is an older replica during an upgrade, not an API without the
 * endpoint: it counts as a failed read, so the list stays, until the old replica had a minute to go.
 */
async function readWorkers(signal: AbortSignal, known: WorkersSnapshot | null | undefined): Promise<WorkersSnapshot | null> {
  const read = await fetchWorkers(signal);
  if (read === null && known && Date.now() - known.receivedAt < WORKERS_RETRY_MS) {
    throw new Error("The API replica that answered can't list workers; it may be older than the others.");
  }
  return read;
}

/**
 * `poll` is on for the Workers view only; elsewhere the answer is read once and goes stale after 30 s. Polls go out even
 * when the browser says it is offline (the API may be on this machine, and a failed read shows as one), and a tab that
 * comes back reads at once.
 */
export function useWorkers({ poll = false, enabled = true }: { poll?: boolean; enabled?: boolean } = {}) {
  return useQuery({
    queryKey: workerKeys.snapshot,
    queryFn: ({ signal, client }) => readWorkers(signal, client.getQueryData<WorkersSnapshot | null>(workerKeys.snapshot)),
    refetchInterval: (query) => {
      if (!poll) return false;
      return query.state.status === 'success' && query.state.data === null ? WORKERS_RETRY_MS : WORKERS_POLL_MS;
    },
    networkMode: poll ? 'always' : 'online',
    refetchOnWindowFocus: poll ? 'always' : false,
    staleTime: poll ? 0 : WORKERS_STALE_MS,
    retry: false,
    enabled,
  });
}
