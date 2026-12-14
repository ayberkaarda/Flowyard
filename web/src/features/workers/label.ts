import type { WorkerEntry } from '../../api/workers';
import { workerConnectionLabel } from '../../domain/worker';

const MAX_KIND = 20;
const MAX_VERSION = 40;

const cut = (text: string, max: number) => (text.length > max ? `${text.slice(0, max - 1)}…` : text);

/**
 * "Java 0.13.0" or "Remote · go 0.13.0". The connection comes from the id; kind and version of a remote worker are its
 * own words. Without a registry entry only the connection is known.
 */
export function workerKindText(workerId: string, entry?: Pick<WorkerEntry, 'kind' | 'version'>): string {
  const connection = workerConnectionLabel(workerId);
  const version = entry?.version ? cut(entry.version, MAX_VERSION) : null;
  if (connection === 'Java') return version ? `Java ${version}` : 'Java';
  const build = [entry?.kind ? cut(entry.kind, MAX_KIND) : null, version].filter(Boolean).join(' ');
  return build ? `Remote · ${build}` : 'Remote';
}

/** The registry's entry for a worker id; a live process before one that is gone. */
export function findWorker(workers: readonly WorkerEntry[] | undefined, workerId: string): WorkerEntry | undefined {
  const known = workers?.filter((w) => w.workerId === workerId) ?? [];
  return known.find((w) => w.state === 'live') ?? known[0];
}

/** The label of the run header's worker count: "workers involved, 1 remote". */
export function involvedWorkersLabel(workerIds: readonly string[]): string {
  const remote = workerIds.filter((id) => workerConnectionLabel(id) === 'Remote').length;
  const noun = workerIds.length === 1 ? 'worker' : 'workers';
  if (remote > 0 && remote === workerIds.length) return `remote ${noun} involved`;
  return remote > 0 ? `${noun} involved, ${String(remote)} remote` : `${noun} involved`;
}
