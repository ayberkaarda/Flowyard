/** How long one read may take. A hung read would otherwise hold back the live events that wait for its answer. */
export const READ_TIMEOUT_MS = 10_000;
/** A whole run is one answer, tens of megabytes at 100,000 tasks: it may take longer. */
export const RUN_READ_TIMEOUT_MS = 60_000;

/** The API took longer than a read may take. */
export class LateAnswerError extends Error {
  constructor(limitMs: number) {
    super(`The API did not answer within ${limitMs / 1000} s.`);
    this.name = 'LateAnswerError';
  }
}

/** One read, given up after `limitMs`, or at once when `signal` aborts. */
export async function withTimeLimit<T>(
  signal: AbortSignal | undefined,
  run: (signal: AbortSignal) => Promise<T>,
  limitMs = READ_TIMEOUT_MS,
): Promise<T> {
  const read = new AbortController();
  const stop = () => {
    read.abort();
  };
  const late = new LateAnswerError(limitMs);
  const timer = setTimeout(() => {
    read.abort(late);
  }, limitMs);
  if (signal?.aborted) stop();
  signal?.addEventListener('abort', stop);
  try {
    return await run(read.signal);
  } catch (error) {
    if (read.signal.reason === late) throw late;
    throw error;
  } finally {
    clearTimeout(timer);
    signal?.removeEventListener('abort', stop);
  }
}
