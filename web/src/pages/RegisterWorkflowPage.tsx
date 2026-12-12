import type { JsonValue, Problem as CompileProblem, SourceNode } from '@flowyard/sdk/json';
import { useEffect, useMemo, useRef, useState } from 'react';
import { Link, useNavigate } from 'react-router';
import { ApiError, NetworkError } from '../api/client';
import { describeError } from '../api/errors';
import { useCheckWorkflow, useRegisterWorkflow } from '../api/queries';
import type { DryRunResult, Problem } from '../api/types';
import { Icon } from '../components/icons';
import { useToast } from '../components/toastContext';
import { storedValue } from '../features/definition/exportDefinition';
import { readFormat, writeFormat, type DefinitionFormat } from '../features/definition/format';
import { FormatSwitch } from '../features/definition/FormatSwitch';
import { compileDefinition, convertDefinition, SdkLoadError, type Compiled } from '../features/definition/text';
import { DefinitionEditor, type EditorHandle } from '../features/register/DefinitionEditor';
import { apiFindings, compileFindings, detailFinding, lineMarks, marksHint, type Finding } from '../features/register/marks';
import { CheckedPanel, CheckFailedPanel, CheckingPanel, Guidance, RejectionPanel, type Rejection } from '../features/register/panels';
import { SAMPLES } from '../features/register/samples';
import { compileHeadline, outcomeTitle } from '../features/register/wording';
import { headlineFor } from '../features/register/violations';

/** What the right-hand card shows. */
type Panel =
  | { kind: 'idle' }
  | { kind: 'checking' }
  | { kind: 'checked'; result: DryRunResult; stored: JsonValue | null; text: string; format: DefinitionFormat; at: Date }
  | { kind: 'rejected'; rejection: Rejection }
  | { kind: 'check-failed' };

function browserRejection(text: string, format: DefinitionFormat, problems: readonly CompileProblem[]): Rejection {
  const findings = compileFindings(problems);
  return { origin: 'browser', status: null, contentType: '', problem: null, findings, text, headline: compileHeadline(findings, format), format };
}

function apiRejection(error: ApiError, compiled: { value: JsonValue; source: SourceNode }, text: string, format: DefinitionFormat, origin: 'check' | 'register'): Rejection {
  const problem: Problem | null = error.problem;
  const violations = problem?.violations ?? [];
  let findings: Finding[] = apiFindings(violations, compiled.value, compiled.source);
  if (violations.length === 0 && problem?.detail && error.status === 400) {
    const finding = detailFinding(problem.detail, compiled.source);
    if (finding) findings = [finding];
  }
  return { origin, status: error.status, contentType: error.contentType, problem, findings, text, headline: headlineFor(problem, violations, error.status), format };
}

/** Answers that say "not now" rather than "not this text": the same text may simply be sent again. */
const RETRYABLE = new Set([408, 409, 425, 429]);

/** The key of the Try again toast, cleared whenever what it would send is no longer what the editor shows. */
const RETRY_TOAST = 'register-retry';

export function RegisterWorkflowPage() {
  // The page keeps its own format: another tab's choice must never relabel this editor's text without converting it.
  const [format, setFormatState] = useState<DefinitionFormat>(readFormat);
  const [text, setText] = useState('');
  const [panel, setPanel] = useState<Panel>({ kind: 'idle' });
  const [offer, setOffer] = useState(false);
  const [busy, setBusy] = useState(false);
  const [announcement, setAnnouncement] = useState('');
  const editor = useRef<EditorHandle>(null);
  const check = useCheckWorkflow();
  const register = useRegisterWorkflow();
  const navigate = useNavigate();
  const toast = useToast();
  const textRef = useRef(text);
  useEffect(() => {
    textRef.current = text;
  }, [text]);

  // Leaving the page takes its Try again along: nothing is ever registered from another page.
  useEffect(
    () => () => {
      toast.clear(RETRY_TOAST);
    },
    [toast],
  );

  const setFormat = (next: DefinitionFormat) => {
    setFormatState(next);
    writeFormat(next);
  };

  const rejection = panel.kind === 'rejected' ? panel.rejection : null;
  const current = rejection !== null && rejection.text === text && rejection.format === format;
  // A refused text stays refused until it changes; an answer that means "not now" may be sent again as it is.
  const refused = current && !RETRYABLE.has(rejection.status ?? 0);
  const marks = useMemo(() => (rejection && current ? lineMarks(text, rejection.findings) : []), [rejection, current, text]);
  const checked = panel.kind === 'checked' ? panel : null;
  const fresh = checked !== null && checked.text === text && checked.format === format;
  const empty = text.trim() === '';
  const registering = register.isPending;
  const checking = check.isPending;
  const blocked = empty || registering || checking || busy || refused;

  // A final line break ends the last line; it does not count as one.
  const lineCount = text.replace(/\n$/, '').split('\n').length;
  const hint =
    marks.length > 0
      ? marksHint(
          marks.map((m) => m.line),
          rejection?.findings.some((f) => f.code === 'CYCLE') ?? false,
        )
      : empty
        ? 'Empty'
        : `${lineCount === 1 ? '1 line' : `${lineCount} lines`}${format === 'yaml' ? ' · compiled in the browser' : ''}`;

  /** Any change to the text: the offer and a pending Try again belong to the text they were made for. */
  const replaceText = (next: string) => {
    setText(next);
    toast.clear(RETRY_TOAST);
  };

  const edit = (next: string) => {
    replaceText(next);
    if (next.trim() === '' || next.trimStart().startsWith('{')) setOffer(false);
  };

  const failedToCompile = (error: unknown) => {
    toast.show({
      tone: 'error',
      message: error instanceof SdkLoadError ? "The YAML compiler didn't load. Check the connection and try again." : `The definition couldn't be compiled: ${describeError(error)}`,
    });
  };

  /** Compiles the text; a refusal is shown and null returned. */
  const compile = async (): Promise<Compiled | null> => {
    setBusy(true);
    try {
      const compiled = await compileDefinition(text, format);
      if (compiled.ok) return compiled;
      setPanel({ kind: 'rejected', rejection: browserRejection(text, format, compiled.problems) });
      setAnnouncement('');
      return null;
    } catch (error) {
      failedToCompile(error);
      return null;
    } finally {
      setBusy(false);
    }
  };

  const runCheck = async () => {
    toast.clear(RETRY_TOAST);
    const compiled = await compile();
    if (!compiled) return;
    const sent = { text, format };
    setPanel({ kind: 'checking' });
    setAnnouncement('Checking the definition.');
    check.mutate(compiled.json, {
      onSuccess: (result) => {
        setPanel({ kind: 'checked', result, stored: storedValue(result.definitionText, undefined), ...sent, at: new Date() });
        setAnnouncement(`Passed the check. ${outcomeTitle(result)}`);
      },
      onError: (error) => {
        // Refusals and failures are announced by their own alert.
        setAnnouncement('');
        if (error instanceof ApiError && error.status < 500) {
          setPanel({ kind: 'rejected', rejection: apiRejection(error, compiled, sent.text, sent.format, 'check') });
        } else {
          setPanel({ kind: 'check-failed' });
        }
      },
    });
  };

  /** Sends a compiled definition; Try again repeats exactly what was sent, and only while the editor still shows it. */
  const sendRegistration = (compiled: Compiled, sent: { text: string; format: DefinitionFormat }) => {
    toast.clear(RETRY_TOAST);
    register.mutate(compiled.json, {
      onSuccess: (wf) => {
        setPanel({ kind: 'idle' });
        toast.show({ tone: 'success', message: `Registered ${wf.name}, version ${wf.version}.` });
        void navigate(`/workflows/${encodeURIComponent(wf.name)}`);
      },
      onError: (error) => {
        if (error instanceof ApiError && error.status < 500) {
          setPanel({ kind: 'rejected', rejection: apiRejection(error, compiled, sent.text, sent.format, 'register') });
        } else {
          const message = error instanceof NetworkError ? "Couldn't reach the API. Nothing was registered." : describeError(error);
          toast.show({
            tone: 'error',
            key: RETRY_TOAST,
            message,
            action: {
              label: 'Try again',
              run: () => {
                sendRegistration(compiled, sent);
              },
            },
          });
        }
      },
    });
  };

  const runRegister = async () => {
    const compiled = await compile();
    if (compiled) sendRegistration(compiled, { text, format });
  };

  const switchFormat = async (next: DefinitionFormat) => {
    setOffer(false);
    if (empty) {
      setFormat(next);
      return;
    }
    // A filled editor converts exactly, or keeps its text and format and says why not. The editor is read-only
    // meanwhile, and the result is applied only to the text it was made from.
    const source = text;
    setBusy(true);
    try {
      const converted = await convertDefinition(source, format, next);
      if (textRef.current !== source) return;
      if (converted.ok) {
        replaceText(converted.text);
        setFormat(next);
        setPanel({ kind: 'idle' });
      } else {
        setPanel({ kind: 'rejected', rejection: browserRejection(source, format, converted.problems) });
      }
    } catch (error) {
      failedToCompile(error);
    } finally {
      setBusy(false);
    }
  };

  const registerLabel = registering ? 'Registering…' : fresh ? (checked.result.outcome === 'unchanged' ? 'Register' : `Register as v${checked.result.version}`) : 'Register';

  return (
    <>
      <nav aria-label="Breadcrumb" className="crumbs">
        <Link to="/workflows">Workflows</Link>
        <span aria-hidden="true">/</span>
        <span aria-current="page">Register</span>
      </nav>
      <h1 className="disp h-m reg-h1">Register a workflow</h1>
      <div className="split">
        <section className="card reg-card" aria-label="Definition">
          <div className="reg-head">
            <div className="reg-head__title">
              <h2 className="panel-title" style={{ fontSize: 15 }}>
                Definition
              </h2>
              <FormatSwitch value={format} onChange={(next) => void switchFormat(next)} disabled={registering || busy} />
            </div>
            <span className="faint reg-head__hint">{hint}</span>
          </div>
          {offer && (
            <>
              <div className="banner banner--info" role="status">
                <Icon name="info" />
                <span>
                  This doesn&apos;t start with <span className="mono">{'{'}</span>. Read it as YAML?
                </span>
              </div>
              <div className="actions reg-offer">
                <button
                  type="button"
                  className="btn btn--compact primary"
                  onClick={() => {
                    setOffer(false);
                    setFormat('yaml');
                    setPanel({ kind: 'idle' });
                  }}
                >
                  Switch to YAML
                </button>
                <button
                  type="button"
                  className="btn btn--compact ghost"
                  onClick={() => {
                    setOffer(false);
                  }}
                >
                  Keep JSON
                </button>
              </div>
            </>
          )}
          <DefinitionEditor
            value={text}
            onChange={edit}
            format={format}
            marks={marks}
            readOnly={registering || busy}
            handle={editor}
            onPaste={(pasted) => {
              if (format === 'json' && empty && pasted.trim() !== '' && !pasted.trimStart().startsWith('{')) setOffer(true);
            }}
          />
          <div className="reg-actions">
            <button
              type="button"
              className="btn ghost reg-actions__sample"
              disabled={registering}
              onClick={() => {
                replaceText(SAMPLES[format]);
                setOffer(false);
                setPanel({ kind: 'idle' });
              }}
            >
              Load sample
            </button>
            <button type="button" className="btn" disabled={blocked} onClick={() => void runCheck()}>
              {checking ? <span className="spin" aria-hidden="true" /> : <Icon name="check" size={15} strokeWidth={1.9} />}
              {checking ? 'Checking…' : 'Check'}
            </button>
            <button type="button" className="btn primary" disabled={blocked} onClick={() => void runRegister()}>
              {registering && <span className="spin" aria-hidden="true" />}
              {registerLabel}
            </button>
          </div>
        </section>
        <span className="sr-only" role="status" aria-live="polite">
          {announcement}
        </span>
        {panel.kind === 'checking' ? (
          <CheckingPanel />
        ) : panel.kind === 'checked' ? (
          <CheckedPanel
            result={panel.result}
            stored={panel.stored}
            format={panel.format}
            at={panel.at}
            stale={!fresh}
            onCheckAgain={() => void runCheck()}
          />
        ) : panel.kind === 'rejected' ? (
          <RejectionPanel
            rejection={panel.rejection}
            onJump={(line, column) => {
              editor.current?.jumpTo(line, column);
            }}
          />
        ) : panel.kind === 'check-failed' ? (
          <CheckFailedPanel onRetry={() => void runCheck()} />
        ) : (
          <Guidance />
        )}
      </div>
    </>
  );
}
