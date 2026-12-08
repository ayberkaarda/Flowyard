import { EmptyState } from '../components/EmptyState';
import { WorkflowsIcon } from '../components/icons';
import { PageHeader } from '../components/PageHeader';

export function WorkflowsPage() {
  return (
    <div className="page">
      <PageHeader
        title="Workflows"
        description="Versioned DAG definitions, validated for cycles and unknown handlers."
      />
      <section className="panel">
        <EmptyState
          icon={<WorkflowsIcon width={20} height={20} />}
          title="No workflow definitions"
          endpoint={{ method: 'POST', path: '/workflows' }}
        >
          Register a definition through the API. Each change creates a new version; existing runs
          keep the version they started with.
        </EmptyState>
      </section>
    </div>
  );
}
