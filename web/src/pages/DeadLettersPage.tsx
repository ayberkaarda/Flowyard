import { EmptyState } from '../components/EmptyState';
import { DeadLetterIcon } from '../components/icons';
import { PageHeader } from '../components/PageHeader';

export function DeadLettersPage() {
  return (
    <div className="page">
      <PageHeader
        title="Dead letters"
        description="Tasks that exhausted their retries, with the last error they reported."
      />
      <section className="panel">
        <EmptyState
          icon={<DeadLetterIcon width={20} height={20} />}
          title="Queue is empty"
          endpoint={{ method: 'GET', path: '/dlq' }}
        >
          When a task runs out of attempts it is parked here instead of blocking its run. Requeueing
          resets its attempt counter.
        </EmptyState>
      </section>
    </div>
  );
}
