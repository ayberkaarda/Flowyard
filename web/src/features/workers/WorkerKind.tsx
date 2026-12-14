import type { WorkerEntry } from '../../api/workers';
import { Icon } from '../../components/icons';
import { workerConnection } from '../../domain/worker';
import { workerKindText } from './label';
import './workers.css';

/** How a worker is connected, and its build when `entry` knows it. `tag` puts it on a grey plate, beside a worker id. */
export function WorkerKind({ workerId, entry, tag = false }: { workerId: string; entry?: WorkerEntry; tag?: boolean }) {
  const text = workerKindText(workerId, entry);
  return (
    <span className={`wk-kind${tag ? ' wk-kind--tag' : ''}`} title={tag ? text : undefined}>
      <Icon name={workerConnection(workerId) === 'worker-api' ? 'remote' : 'database'} size={13} strokeWidth={1.6} />
      <span>{text}</span>
    </span>
  );
}
