import { useState } from 'react';
import { Link, useNavigate } from 'react-router';
import { describeError } from '../api/errors';
import { useStartRun, useWorkflows } from '../api/queries';
import { useToast } from './toastContext';

/** Inline confirmation for starting a run: pick a workflow, start it, land on the new run. */
export function StartRunPanel({ onClose }: { onClose: () => void }) {
  const workflows = useWorkflows();
  const start = useStartRun();
  const navigate = useNavigate();
  const toast = useToast();
  const [chosen, setChosen] = useState<string>('');
  const names = workflows.data?.map((w) => w.name) ?? [];
  const selected = chosen || names[0] || '';

  if (workflows.isSuccess && names.length === 0) {
    return (
      <section className="confirm" aria-labelledby="start-title">
        <h3 id="start-title" className="disp">Nothing to start yet.</h3>
        <p>Runs start from a registered workflow. Register one first; it takes a JSON definition.</p>
        <div className="actions actions--end">
          <button type="button" className="btn ghost" onClick={onClose}>
            Close
          </button>
          <Link to="/workflows/new" className="btn primary">
            Register workflow
          </Link>
        </div>
      </section>
    );
  }

  return (
    <section className="confirm" aria-labelledby="start-title">
      <h3 id="start-title" className="disp">Start a run</h3>
      <p>The run uses the latest version of the workflow and shows up live in the list.</p>
      <div className="actions" style={{ alignItems: 'center' }}>
        <label className="select">
          Workflow
          <select
            value={selected}
            onChange={(e) => {
              setChosen(e.target.value);
            }}
            disabled={!names.length}
          >
            {names.map((name) => (
              <option key={name} value={name}>
                {name}
              </option>
            ))}
          </select>
        </label>
        <span className="grow" />
        <button type="button" className="btn ghost" onClick={onClose}>
          Not now
        </button>
        <button
          type="button"
          className="btn primary"
          disabled={!selected || start.isPending}
          onClick={() => {
            start.mutate(
              { workflow: selected },
              {
                onSuccess: (run) => {
                  void navigate(`/runs/${run.id}`);
                },
                onError: (error) => {
                  toast.show({ tone: 'error', message: describeError(error), sticky: false });
                },
              },
            );
          }}
        >
          {start.isPending ? 'Starting…' : 'Start run'}
        </button>
      </div>
    </section>
  );
}
