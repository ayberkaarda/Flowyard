/** How long one read may take. A hung read would otherwise hold back the live events that wait for its answer. */
export const READ_TIMEOUT_MS = 10_000;

/** The API took longer than a read may take. */
export class LateAnswerError extends Error {
  constructor() {
    super(`The API did not answer within ${READ_TIMEOUT_MS / 1000} s.`);
    this.name = 'LateAnswerError';
  }
}

/** One read, given up after READ_TIMEOUT_MS, or at once when `signal` aborts. */
export async function withTimeLimit<T>(signal: AbortSignal | undefined, run: (signal: AbortSignal) => Promise<T>): Promise<T> {
  const read = new AbortController();
  const stop = () => {
    read.abort();
  };
  const late = new LateAnswerError();
  const timer = setTimeout(() => {
    read.abort(late);
  }, READ_TIMEOUT_MS);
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
