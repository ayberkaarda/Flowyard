/**
 * How a worker reached the API. Remote workers (the worker API) always carry a `:` in their id, which
 * is the credential, a colon and the instance; the Java worker's identity refuses a colon. So the id alone
 * tells the two apart, for tasks, events, replay and dead letters, whatever the registry still knows.
 */
export type WorkerConnection = 'database' | 'worker-api';

export function workerConnection(workerId: string): WorkerConnection {
  return workerId.includes(':') ? 'worker-api' : 'database';
}

/** The credential part of a remote worker id; null for a Java worker. */
export function workerCredential(workerId: string): string | null {
  const at = workerId.indexOf(':');
  return at > 0 ? workerId.slice(0, at) : null;
}

/** The label the run detail shows when the registry has no kind for the worker. */
export function workerConnectionLabel(workerId: string): 'Java' | 'Remote' {
  return workerConnection(workerId) === 'worker-api' ? 'Remote' : 'Java';
}
