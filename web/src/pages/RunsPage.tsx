import { Suspense, lazy } from 'react';
import { EmptyState } from '../components/EmptyState';
import { RunsIcon } from '../components/icons';
import { PageHeader } from '../components/PageHeader';
import { countByState } from '../features/dag/counts';
import { DEMO_DAG } from '../features/dag/demoDag';
import { StateLegend } from '../features/dag/StateLegend';

// The graph renderer is the heaviest dependency; keep it out of the initial bundle.
const DagView = lazy(() =>
  import('../features/dag/DagView').then((module) => ({ default: module.DagView })),
);

const RUN_COLUMNS = ['Run', 'Workflow', 'State', 'Progress', 'Started', 'Duration'];
const demoCounts = countByState(DEMO_DAG);

export function RunsPage() {
  return (
    <div className="page">
      <PageHeader title="Runs" description="Every execution of a workflow, newest first." />

      <section className="panel" aria-labelledby="runs-table-title">
        <h2 id="runs-table-title" className="visually-hidden">
          Run list
        </h2>
        <table className="data-table">
          <thead>
            <tr>
              {RUN_COLUMNS.map((column) => (
                <th key={column} scope="col">
                  {column}
                </th>
              ))}
            </tr>
          </thead>
          <tbody>
            <tr>
              <td colSpan={RUN_COLUMNS.length} className="data-table__empty">
                <EmptyState
                  icon={<RunsIcon width={20} height={20} />}
                  title="No runs yet"
                  endpoint={{ method: 'POST', path: '/workflows/{name}/runs' }}
                >
                  Runs appear here the moment a workflow is triggered, and update live as workers
                  claim and complete their tasks.
                </EmptyState>
              </td>
            </tr>
          </tbody>
        </table>
      </section>

      <section className="panel" aria-labelledby="sample-graph-title">
        <header className="panel__header">
          <div>
            <h2 id="sample-graph-title" className="panel__title">
              Sample run graph
            </h2>
            <p className="panel__subtitle">
              How a live run reads: one node per task, coloured and shaped by its state.
            </p>
          </div>
          <span className="tag">Static preview</span>
        </header>
        <div className="panel__canvas">
          <Suspense fallback={null}>
            <DagView graph={DEMO_DAG} ariaLabel="Sample workflow graph showing every task state" />
          </Suspense>
        </div>
        <footer className="panel__footer">
          <StateLegend counts={demoCounts} />
        </footer>
      </section>
    </div>
  );
}
