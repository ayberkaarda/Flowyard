import { Fragment, useMemo, useRef, useState } from 'react';
import { Link, useNavigate } from 'react-router';
import { ApiError } from '../api/client';
import { describeError } from '../api/errors';
import { useRegisterWorkflow } from '../api/queries';
import type { Problem, Violation } from '../api/types';
import { formatDefinition } from '../components/json';
import { useToast } from '../components/toastContext';
import { StateChip } from '../components/ui';
import { CycleFigure } from '../features/register/CycleFigure';
import { badLines, fanOutHint, headlineFor, jsonErrorLine, parseCycle } from '../features/register/violations';

const SAMPLE = `{
  "name": "hello-flow",
  "tasks": [
    { "key": "fetch", "handler": "echo", "input": { "message": "fetched" } },
    { "key": "transform", "handler": "echo", "dependsOn": ["fetch"], "input": { "message": "shaped" } },
    { "key": "publish", "handler": "echo", "dependsOn": ["transform"], "input": { "message": "done" } }
  ]
}`;

interface Rejection {
  status: number | null;
  contentType: string;
  problem: Problem | null;
  violations: Violation[];
  /** The exact text that was rejected: marks go away once it changes. */
  text: string;
  localLine?: number | null;
}

function Editor({ value, onChange, marks }: { value: string; onChange: (v: string) => void; marks: ReadonlySet<number> }) {
  const lineCount = value.split('\n').length;
  const area = useRef<HTMLTextAreaElement>(null);
  return (
    <div className="editor">
      <div className="editor__gutter" aria-hidden="true">
        {Array.from({ length: lineCount }, (_, i) => i + 1).join('\n')}
      </div>
      <div className="editor__area">
        <div className="editor__marks" aria-hidden="true">
          {[...marks].map((n) => (
            <span key={n} style={{ top: (n - 1) * 20 }} />
          ))}
        </div>
        <textarea
          ref={area}
          value={value}
          spellCheck={false}
          autoCapitalize="off"
          autoComplete="off"
          aria-label="Definition JSON"
          rows={Math.max(16, lineCount)}
          onChange={(e) => {
            onChange(e.target.value);
          }}
          onKeyDown={(e) => {
            // Tab indents instead of leaving the editor; Esc then Tab still moves focus on.
            if (e.key === 'Tab' && !e.shiftKey) {
              e.preventDefault();
              const el = e.currentTarget;
              const { selectionStart, selectionEnd } = el;
              const next = `${value.slice(0, selectionStart)}  ${value.slice(selectionEnd)}`;
              onChange(next);
              requestAnimationFrame(() => {
                el.selectionStart = el.selectionEnd = selectionStart + 2;
              });
            }
          }}
          style={{ height: Math.max(16, lineCount) * 20 }}
        />
      </div>
    </div>
  );
}

function Guidance() {
  return (
    <section className="card card--pad" aria-label="How registration works" style={{ flex: '1 1 560px', display: 'flex', flexDirection: 'column', gap: 18 }}>
      <span className="label">Before you register</span>
      <h2 className="disp" style={{ fontSize: 36, lineHeight: 1 }}>
        One name, many versions.
      </h2>
      <p className="muted">
        Posting a definition under an existing name creates a new version only when something changed. The API checks it
        first and answers with every problem it finds at once.
      </p>
      <dl className="kv" style={{ gridTemplateColumns: '150px minmax(0, 1fr)' }}>
        <dt>Keys</dt>
        <dd>unique within the workflow</dd>
        <dt>Handlers</dt>
        <dd>
          <span className="mono">echo</span>, <span className="mono">sleep</span>, <span className="mono">http.call</span>,{' '}
          <span className="mono">fail.randomly</span>, <span className="mono">collect</span>
        </dd>
        <dt>dependsOn</dt>
        <dd>names other tasks; no task may depend on itself, directly or around a loop</dd>
        <dt>fanOut</dt>
        <dd>
          <span className="mono">{'{ "from": "list", "path": "$.items" }'}</span> runs the task once per item of another task's output;{' '}
          <span className="mono">{'${item.name}'}</span> and <span className="mono">{'${index}'}</span> fill its input. Tasks that list it in
          dependsOn wait for every item.
        </dd>
        <dt>Retries</dt>
        <dd>
          <span className="mono">maxAttempts</span>, <span className="mono">backoffMillis</span>, <span className="mono">timeoutMillis</span> are
          optional
        </dd>
      </dl>
    </section>
  );
}

function RejectionPanel({ rejection }: { rejection: Rejection }) {
  const { violations, problem } = rejection;
  const cycle = violations.map((v) => (v.code === 'CYCLE' ? parseCycle(v.message) : null)).find((c) => c !== null) ?? null;
  const headline = rejection.status === null ? "This isn't valid JSON." : headlineFor(problem, violations);
  return (
    <section
      className="card card--pad"
      aria-label="Validation result"
      role="alert"
      style={{ flex: '1 1 560px', display: 'flex', flexDirection: 'column', gap: 18 }}
    >
      <div style={{ display: 'flex', flexWrap: 'wrap', alignItems: 'center', gap: 10 }}>
        <StateChip state="dead" label="Rejected" />
        <span className="mono muted">{rejection.status === null ? 'checked in the browser, nothing sent' : `${rejection.status} · ${rejection.contentType || 'response'}`}</span>
      </div>
      <h2 className="disp" style={{ fontSize: 36, lineHeight: 1 }}>
        {headline}
      </h2>
      <div style={{ display: 'flex', flexWrap: 'wrap', gap: 24, alignItems: 'center' }}>
        {cycle && <CycleFigure keys={cycle} />}
        <div style={{ flex: '1 1 200px', minWidth: 0, display: 'flex', flexDirection: 'column', gap: 10 }}>
          <span className="label">{violations.length > 1 ? `${violations.length} violations` : 'Violation'}</span>
          {violations.length > 0 ? (
            violations.map((v, i) => {
              const hint = fanOutHint(v);
              return (
                <Fragment key={i}>
                  <pre className="err" data-testid="violation">
                    {v.code}
                    {v.path ? ` · ${v.path}` : ''}
                    {'\n'}
                    {v.message}
                  </pre>
                  {hint && (
                    <p className="vhint" data-testid="violation-hint">
                      {hint}
                    </p>
                  )}
                </Fragment>
              );
            })
          ) : (
            <pre className="err">{problem?.detail ?? problem?.title ?? 'The API rejected the definition.'}</pre>
          )}
          {cycle && (
            <p className="muted">
              Arrows follow execution order, so {cycle[0]} -&gt; {cycle[1]} means {cycle[1]} depends on {cycle[0]}. Remove one dependency,
              for example "{cycle[cycle.length - 1]}" from {cycle[0]}'s dependsOn, to break the loop.
            </p>
          )}
        </div>
      </div>
    </section>
  );
}

export function RegisterWorkflowPage() {
  const [text, setText] = useState(SAMPLE);
  const [rejection, setRejection] = useState<Rejection | null>(null);
  const register = useRegisterWorkflow();
  const navigate = useNavigate();
  const toast = useToast();

  const stale = rejection !== null && rejection.text !== text;
  const marks = useMemo(() => {
    if (!rejection || stale) return new Set<number>();
    if (rejection.status === null) return new Set(rejection.localLine ? [rejection.localLine] : []);
    return badLines(text, rejection.violations);
  }, [rejection, stale, text]);
  const hint =
    marks.size > 0
      ? (() => {
          const sorted = [...marks].sort((a, b) => a - b);
          const first = sorted[0] ?? 0;
          const last = sorted[sorted.length - 1] ?? 0;
          if (rejection?.violations.some((v) => v.code === 'CYCLE')) {
            return sorted.length > 1 && last - first === sorted.length - 1 ? `Lines ${first} to ${last} form the loop` : `Lines ${sorted.join(', ')} form the loop`;
          }
          return sorted.length === 1 ? `Line ${first} needs a look` : `Lines ${sorted.join(', ')} need a look`;
        })()
      : 'Paste or edit the JSON definition';

  const submit = () => {
    try {
      JSON.parse(text);
    } catch (error) {
      setRejection({ status: null, contentType: '', problem: null, violations: [], text, localLine: jsonErrorLine(text, error) });
      return;
    }
    register.mutate(text, {
      onSuccess: (wf) => {
        setRejection(null);
        toast.show({ tone: 'success', message: `Registered ${wf.name}, version ${wf.version}.` });
        void navigate(`/workflows/${encodeURIComponent(wf.name)}`);
      },
      onError: (error) => {
        if (error instanceof ApiError && error.status < 500) {
          setRejection({
            status: error.status,
            contentType: error.contentType,
            problem: error.problem,
            violations: error.problem?.violations ?? [],
            text,
          });
        } else {
          toast.show({ tone: 'error', message: describeError(error), sticky: false });
        }
      },
    });
  };

  return (
    <>
      <nav aria-label="Breadcrumb" className="crumbs">
        <Link to="/workflows">Workflows</Link>
        <span aria-hidden="true">/</span>
        <span aria-current="page">Register</span>
      </nav>
      <h1 className="disp h-m">Register a workflow</h1>
      <div className="split">
        <section className="card" aria-label="Definition" style={{ flex: '1 1 560px', padding: 24, display: 'flex', flexDirection: 'column', gap: 14 }}>
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 12 }}>
            <h2 className="panel-title" style={{ fontSize: 15 }}>
              Definition JSON
            </h2>
            <span className="faint" style={{ fontSize: 13 }}>
              {hint}
            </span>
          </div>
          <Editor value={text} onChange={setText} marks={marks} />
          <div className="actions actions--end" style={{ marginTop: 'auto' }}>
            <button
              type="button"
              className="btn"
              onClick={() => {
                try {
                  setText(formatDefinition(JSON.parse(text)));
                } catch (error) {
                  setRejection({ status: null, contentType: '', problem: null, violations: [], text, localLine: jsonErrorLine(text, error) });
                }
              }}
            >
              Tidy JSON
            </button>
            <button type="button" className="btn primary" disabled={register.isPending || (rejection !== null && !stale)} onClick={submit}>
              {register.isPending ? 'Registering…' : 'Register'}
            </button>
          </div>
        </section>
        {rejection ? <RejectionPanel rejection={rejection} /> : <Guidance />}
      </div>
    </>
  );
}
