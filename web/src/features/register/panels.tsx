import type { JsonValue } from '@flowyard/sdk/json';
import { Fragment, useMemo, useState, type ReactNode } from 'react';
import { Link } from 'react-router';
import type { DryRunResult, Problem } from '../../api/types';
import { Icon } from '../../components/icons';
import { useToast } from '../../components/toastContext';
import { clock } from '../../domain/format';
import { FORMAT_LABEL, type DefinitionFormat } from '../definition/format';
import { highlightLine } from '../definition/highlight';
import { ScrollCode } from '../definition/ScrollCode';
import { renderDefinition } from '../definition/text';
import { useYamlSdk } from '../definition/useYamlSdk';
import { CycleFigure } from './CycleFigure';
import { caseHint, type Finding } from './marks';
import { fanOutHint, parseCycle } from './violations';
import { AMBIGUOUS_HINT, readings } from './wording';

/** A refused definition: found in the browser (status null) or answered by the API. */
export interface Rejection {
  origin: 'browser' | 'check' | 'register';
  status: number | null;
  contentType: string;
  problem: Problem | null;
  findings: Finding[];
  /** The exact text and format that were refused: marks go away once either changes. */
  text: string;
  format: DefinitionFormat;
  headline: string;
}

const CARD = 'card reg-result';

function PassedChip() {
  return (
    <span className="chip s-succeeded">
      <Icon name="check" size={15} strokeWidth={1.9} />
      Passed the check
    </span>
  );
}

function RejectedChip() {
  return (
    <span className="chip s-dead">
      <Icon name="close" size={15} strokeWidth={1.9} />
      Rejected
    </span>
  );
}

export function Guidance() {
  return (
    <section className={CARD} aria-label="How registration works">
      <span className="label">Before you register</span>
      <h2 className="disp reg-result__title">One name, many versions.</h2>
      <p className="muted">
        A definition under an existing name becomes a new version only when something changed. Check tells you which, without storing
        anything.
      </p>
      <dl className="kv" style={{ gridTemplateColumns: '150px minmax(0, 1fr)' }}>
        <dt>JSON or YAML</dt>
        <dd>YAML is turned into JSON here, in the browser, before anything is sent</dd>
        <dt>YAML rules</dt>
        <dd>
          one document; no anchors, tags or duplicate keys; quote values such as <span className="mono">yes</span>,{' '}
          <span className="mono">on</span>, <span className="mono">0755</span> or <span className="mono">2026-12-12</span>
        </dd>
        <dt>Keys</dt>
        <dd>unique within the workflow</dd>
        <dt>Handlers</dt>
        <dd>
          <span className="mono">echo</span>, <span className="mono">sleep</span>, <span className="mono">http.call</span>,{' '}
          <span className="mono">fail.randomly</span>, <span className="mono">collect</span>
        </dd>
        <dt>dependsOn</dt>
        <dd>names other tasks; no loops</dd>
        <dt>fanOut</dt>
        <dd>
          <span className="mono">{'{ "from": "list", "path": "$.items" }'}</span> runs the task once per item of another task&apos;s output;{' '}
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

export function CheckingPanel() {
  return (
    <section className={CARD} aria-label="Checking" aria-busy="true">
      <span className="sr-only" role="status">
        Checking the definition
      </span>
      <div className="row-gap">
        <span className="sk" style={{ width: 150, height: 26, borderRadius: 999 }} />
        <span className="sk" style={{ width: 190, height: 14 }} />
      </div>
      <div className="row-gap" style={{ gap: 20, alignItems: 'flex-end' }}>
        <span className="sk" style={{ width: 92, height: 64, borderRadius: 12 }} />
        <div style={{ flex: '1 1 auto', display: 'flex', flexDirection: 'column', gap: 10 }}>
          <span className="sk" style={{ height: 22, width: '86%' }} />
          <span className="sk" style={{ height: 14, width: '64%' }} />
        </div>
      </div>
      <span className="sk" style={{ height: 96, borderRadius: 12 }} />
    </section>
  );
}

function outcomeWords(result: DryRunResult): { title: string; body: ReactNode } {
  if (result.outcome === 'new-workflow') {
    return { title: `Registering creates ${result.name}.`, body: 'No workflow has this name yet. It starts at version 1.' };
  }
  if (result.outcome === 'unchanged') {
    return {
      title: 'Nothing would change.',
      body: `v${result.version} already has this stored form. Registering returns v${result.version} and stores nothing.`,
    };
  }
  return {
    title: `Registering makes version ${result.version}.`,
    body: (
      <>
        <b>{result.name}</b> is at v{result.version - 1} and this definition differs from it. Runs already started keep their version.
      </>
    ),
  };
}

function StoredForm({ name, stored, format }: { name: string; stored: JsonValue; format: DefinitionFormat }) {
  const { yaml } = useYamlSdk(format === 'yaml');
  const toast = useToast();
  const [open, setOpen] = useState(false);
  const text = useMemo(() => renderDefinition(stored, format, yaml), [stored, format, yaml]);
  if (text === null) return <span className="sk" style={{ height: 96, borderRadius: 12 }} />;
  const lines = text.replace(/\n$/, '').split('\n').length;
  return (
    <div className={open ? 'stored-form stored-form--open' : 'stored-form'}>
      <button
        type="button"
        className="btn stored-form__toggle"
        aria-expanded={open}
        onClick={() => {
          setOpen(!open);
        }}
      >
        Stored form · {lines} lines
        <Icon name={open ? 'chevronUp' : 'chevronDown'} size={14} strokeWidth={2} />
      </button>
      <div className="stored-form__body">
        <div className="stored-form__head">
          <h3 className="panel-title">Stored form</h3>
          <div className="stored-form__tools">
            <span className="faint">
              {FORMAT_LABEL[format]} · defaults filled in · {lines} lines
            </span>
            <button
              type="button"
              className="btn btn--compact"
              onClick={() => {
                void navigator.clipboard
                  .writeText(text)
                  .then(() => {
                    toast.show({ tone: 'success', message: `Copied the stored form of ${name} as ${FORMAT_LABEL[format]}.` });
                  })
                  .catch(() => undefined);
              }}
            >
              <Icon name="copy" size={15} strokeWidth={1.6} />
              Copy
            </button>
          </div>
        </div>
        <ScrollCode text={text} label={`Stored form of ${name}`} maxHeight={452} highlight={(line) => highlightLine(line, format)} />
      </div>
    </div>
  );
}

export function CheckedPanel({
  result,
  stored,
  format,
  at,
  stale,
  onCheckAgain,
}: {
  result: DryRunResult;
  stored: JsonValue | null;
  format: DefinitionFormat;
  at: Date;
  stale: boolean;
  onCheckAgain: () => void;
}) {
  const words = outcomeWords(result);
  const time = clock(at).slice(0, 5);
  const verdict = (
    <>
      <div className="row-gap">
        <PassedChip />
        <span className="mono muted reg-result__sub check-verdict__sub">dry run · 200 · nothing written</span>
      </div>
      <div className="check-verdict">
        <span className={result.outcome === 'unchanged' ? 'vbig vbig--mute disp' : 'vbig disp'}>v{result.version}</span>
        <div className="check-verdict__text">
          <h2 className="disp check-verdict__title">{words.title}</h2>
          <p className="muted check-verdict__body">{stale ? `Checked at ${time}, before the last edit.` : words.body}</p>
        </div>
      </div>
    </>
  );
  if (stale) {
    return (
      <section className={CARD} aria-label="Check result">
        <div className="banner banner--info" role="status">
          <Icon name="info" />
          <span>
            The definition changed since this check.{' '}
            <button type="button" className="linkbtn" onClick={onCheckAgain}>
              Check again
            </button>
          </span>
        </div>
        <div className="stale">{verdict}</div>
      </section>
    );
  }
  return (
    <section className={CARD} aria-label="Check result">
      {verdict}
      {result.outcome === 'unchanged' && (
        <div>
          <Link className="btn" to={`/workflows/${encodeURIComponent(result.name)}?v=${String(result.version)}`}>
            Open v{result.version}
          </Link>
        </div>
      )}
      {stored !== null && <StoredForm name={result.name} stored={stored} format={format} />}
      <p className="note">Checked at {time}. The answer is advisory: a registration made meanwhile can change it.</p>
    </section>
  );
}

export function CheckFailedPanel({ onRetry }: { onRetry: () => void }) {
  return (
    <section className="card empty reg-failed" role="alert" aria-label="Check failed">
      <span className="reg-failed__dot" aria-hidden="true">
        <Icon name="close" size={22} strokeWidth={1.9} />
      </span>
      <h2 className="disp empty__title">Couldn&apos;t check.</h2>
      <p>The API didn&apos;t answer. Nothing was stored, and your text stays as it is.</p>
      <div>
        <button type="button" className="btn" onClick={onRetry}>
          Try again
        </button>
      </div>
    </section>
  );
}

function spotLabel(line: number, column: number | undefined): string {
  return column === undefined ? `Line ${line}` : `Line ${line}, column ${column}`;
}

/** The kind of problem, from its URN (`urn:flowyard:problem:unsupported-media-type` gives `unsupported-media-type`). */
function problemKind(problem: Problem | null): string {
  return problem?.type?.split(':').pop() ?? problem?.title ?? '';
}

export function RejectionPanel({ rejection, onJump }: { rejection: Rejection; onJump: (line: number, column?: number) => void }) {
  const { findings, problem, status } = rejection;
  const cycle = findings.map((f) => (f.code === 'CYCLE' ? parseCycle(f.message) : null)).find((c) => c !== null) ?? null;
  const ambiguous = findings.length === 1 && findings[0] ? readings(findings[0]) : null;
  const sub =
    rejection.origin === 'browser'
      ? rejection.format === 'yaml'
        ? 'compiled in the browser · nothing sent'
        : 'checked in the browser, nothing sent'
      : `${rejection.origin === 'check' ? 'dry run · ' : ''}${String(status)} · ${rejection.contentType || 'response'}`;
  const showFindings = findings.length > 0 && status !== 415;
  return (
    <section className={CARD} aria-label="Validation result" role="alert">
      <div className="row-gap">
        <RejectedChip />
        <span className="mono muted reg-result__sub">{sub}</span>
      </div>
      <h2 className="disp reg-result__headline">{rejection.headline}</h2>
      <div className="reg-findings">
        {cycle && <CycleFigure keys={cycle} />}
        <div className="reg-findings__list">
          {showFindings && <span className="label">{findings.length > 1 ? `${findings.length} violations` : 'Violation'}</span>}
          {showFindings ? (
            findings.map((f, i) => {
              const hint = f.code === '' ? caseHint(f.path) : fanOutHint({ code: f.code, path: f.path, message: f.message });
              return (
                <div className="vio" key={i}>
                  <pre className="err" data-testid="violation">
                    {f.code === '' ? f.message : `${f.code}${f.path ? ` · ${f.path}` : ''}\n${f.message}`}
                  </pre>
                  {f.spots.length > 0 && (
                    <div className="vio__spots">
                      {f.spots.slice(0, 6).map((s) => (
                        <button
                          key={`${String(s.line)}:${String(s.column ?? 0)}`}
                          type="button"
                          className="ln"
                          onClick={() => {
                            onJump(s.line, s.column);
                          }}
                        >
                          {spotLabel(s.line, f.exact ? s.column : undefined)}
                          <Icon name="chevronRight" size={12} strokeWidth={2} />
                        </button>
                      ))}
                    </div>
                  )}
                  {hint && (
                    <p className="vhint" data-testid="violation-hint">
                      {hint}
                    </p>
                  )}
                  {ambiguous && <p className="vhint">{AMBIGUOUS_HINT}</p>}
                </div>
              );
            })
          ) : (
            <pre className="err">
              {status === 415 && problemKind(problem) ? `${problemKind(problem)}\n` : ''}
              {problem?.detail ?? problem?.title ?? 'The API rejected the definition.'}
            </pre>
          )}
          {cycle && (
            <p className="muted">
              Arrows follow execution order, so {cycle[0]} -&gt; {cycle[1]} means {cycle[1]} depends on {cycle[0]}. Remove one dependency,
              for example &quot;{cycle[cycle.length - 1]}&quot; from {cycle[0]}&apos;s dependsOn, to break the loop.
            </p>
          )}
        </div>
      </div>
      {ambiguous && (
        <div className="reads">
          <span className="label">Reader</span>
          <span className="label">
            Reads <span className="mono">{ambiguous.shown}</span> as
          </span>
          {ambiguous.rows.map((r) => (
            <Fragment key={r.reader}>
              <span>{r.reader}</span>
              <span className="mono">{r.reads}</span>
            </Fragment>
          ))}
          {ambiguous.instead.map((line, i) => (
            <Fragment key={line}>
              <span>{i === 0 ? 'Write instead' : ''}</span>
              <span className="mono">{line}</span>
            </Fragment>
          ))}
        </div>
      )}
      {status === 415 && (
        <p className="note">This page always sends compiled JSON; something between the browser and the API changed the request.</p>
      )}
    </section>
  );
}
