import { useMemo } from 'react';
import { Link, Navigate, useNavigate, useParams, useSearchParams } from 'react-router';
import { describeError } from '../api/errors';
import { useStartRun, useWorkflow, useWorkflowVersion, useWorkflows } from '../api/queries';
import type { WorkflowDefinition } from '../api/types';
import { CodeView } from '../components/CodeView';
import { ErrorCard } from '../components/ErrorCard';
import { formatDefinition } from '../components/json';
import { Icon } from '../components/icons';
import { useToast } from '../components/toastContext';
import { Skeleton, StateChip } from '../components/ui';
import { dayMonth, dayMonthTime, plural } from '../domain/format';
import { FanOutTemplates } from '../features/workflows/FanOutTemplates';

function summarize(definition: WorkflowDefinition | undefined): string {
  const tasks = Array.isArray(definition?.tasks) ? definition.tasks : [];
  const deps = tasks.reduce((n, t) => n + (Array.isArray(t.dependsOn) ? t.dependsOn.length : 0), 0);
  const handlers = new Set(tasks.map((t) => t.handler)).size;
  const fanOuts = tasks.filter((t) => t.fanOut).length;
  const fan = fanOuts > 0 ? ` · ${plural(fanOuts, 'fan-out')}` : '';
  return `${plural(tasks.length, 'task')} · ${plural(deps, 'dependency', 'dependencies')} · ${plural(handlers, 'handler')}${fan}`;
}

function WorkflowDetailCard({ name }: { name: string }) {
  const [params, setParams] = useSearchParams();
  const workflow = useWorkflow(name);
  const latest = workflow.data?.latest.version ?? null;
  const requested = Number(params.get('v'));
  const version = Number.isInteger(requested) && requested > 0 ? requested : latest;
  const shown = useWorkflowVersion(name, version !== latest ? version : null);
  const definition = version === latest ? workflow.data?.latest.definition : shown.data?.definition;
  const text = useMemo(() => (definition ? formatDefinition(definition) : ''), [definition]);
  const start = useStartRun();
  const navigate = useNavigate();
  const toast = useToast();

  if (workflow.isError) return <ErrorCard title={`${name} didn't load.`} error={workflow.error} onRetry={() => void workflow.refetch()} />;

  const versions = [...(workflow.data?.versions ?? [])].sort((a, b) => b.version - a.version);

  return (
    <section className="card wf-detail" aria-label={name}>
      <div className="phead" style={{ gap: '16px 32px' }}>
        <div className="phead__title">
          <h2 className="disp h-m" style={{ overflowWrap: 'anywhere' }}>
            {name}
          </h2>
          <span className="muted">{definition ? `Version ${version ?? ''} · ${summarize(definition)}` : 'Loading…'}</span>
        </div>
        <div className="actions">
          <button
            type="button"
            className="btn"
            disabled={!definition}
            onClick={() => {
              void navigator.clipboard
                .writeText(JSON.stringify(definition, null, 2))
                .then(() => {
                  toast.show({ tone: 'success', message: `Copied ${name} v${version ?? ''} as JSON.` });
                })
                .catch(() => undefined);
            }}
          >
            Copy JSON
          </button>
          <button
            type="button"
            className="btn primary"
            disabled={!version || start.isPending}
            onClick={() => {
              start.mutate(
                { workflow: name, version: version ?? undefined },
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
            {start.isPending ? 'Starting…' : 'Start a run'}
          </button>
        </div>
      </div>
      <div className="split" style={{ gap: 32 }}>
        <div style={{ flex: '1 1 280px' }}>
          <h3 className="panel-title" style={{ marginBottom: 4 }}>
            Versions
          </h3>
          {workflow.isPending ? (
            <Skeleton width="100%" height={120} />
          ) : (
            <ol className="versions">
              {versions.map((v) => (
                <li key={v.version} aria-current={v.version === version ? 'true' : undefined}>
                  <span className="disp vno">v{v.version}</span>
                  <div>
                    <div className="vhead">
                      <b>{dayMonthTime(v.createdAt)}</b>
                      {v.version === latest && <StateChip state="succeeded" label="Latest" small />}
                    </div>
                    {v.version === version ? (
                      <span className="muted" style={{ fontSize: 13.5 }}>
                        Shown on the right.
                      </span>
                    ) : (
                      <button
                        type="button"
                        className="linkbtn"
                        onClick={() => {
                          setParams(v.version === latest ? {} : { v: String(v.version) }, { replace: true });
                        }}
                      >
                        View definition
                      </button>
                    )}
                  </div>
                </li>
              ))}
            </ol>
          )}
        </div>
        <div style={{ flex: '2 1 460px', display: 'flex', flexDirection: 'column', gap: 8 }}>
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 12 }}>
            <h3 className="panel-title">Definition · v{version ?? ''}</h3>
            <span className="faint" style={{ fontSize: 13 }}>
              defaults filled in on save
            </span>
          </div>
          {definition && <FanOutTemplates definition={definition} />}
          {text ? <CodeView text={text} label={`Definition of ${name} version ${version ?? ''}`} /> : <Skeleton width="100%" height={320} radius={12} />}
        </div>
      </div>
    </section>
  );
}

export function WorkflowsPage() {
  const { name } = useParams();
  const workflows = useWorkflows();
  const list = workflows.data ?? [];

  if (!name && list[0]) return <Navigate to={`/workflows/${encodeURIComponent(list[0].name)}`} replace />;

  return (
    <>
      <div className="phead">
        <div className="phead__title">
          <h1 className="disp h-l">Workflows</h1>
          <p>Each registration with a changed definition becomes a new version. Runs keep the version they started with.</p>
        </div>
        <Link to="/workflows/new" className="btn primary">
          <Icon name="plus" />
          Register workflow
        </Link>
      </div>

      {workflows.isError ? (
        <ErrorCard title="Workflows didn't load." error={workflows.error} onRetry={() => void workflows.refetch()} />
      ) : workflows.isSuccess && list.length === 0 ? (
        <section className="card empty" aria-label="No workflows">
          <h2 className="disp empty__title">No workflows yet.</h2>
          <p>Register a definition here or from the API; every change becomes a new version.</p>
          <code className="mono">POST /workflows</code>
          <div>
            <Link to="/workflows/new" className="btn primary">
              Register workflow
            </Link>
          </div>
        </section>
      ) : (
        <div className="split" style={{ alignItems: 'flex-start' }}>
          <nav className="card wf-list" aria-label="Workflows">
            <div className="wf-list__count">{workflows.isPending ? 'Loading…' : plural(list.length, 'workflow')}</div>
            {list.map((w) => (
              <Link key={w.name} to={`/workflows/${encodeURIComponent(w.name)}`} aria-current={w.name === name ? 'true' : undefined}>
                <div>
                  <b>{w.name}</b>
                  <span>
                    {plural(w.versionCount, 'version')} · updated {dayMonth(w.updatedAt)}
                  </span>
                </div>
                <span className="disp">v{w.latestVersion}</span>
              </Link>
            ))}
          </nav>
          {name && <WorkflowDetailCard key={name} name={name} />}
        </div>
      )}
    </>
  );
}
