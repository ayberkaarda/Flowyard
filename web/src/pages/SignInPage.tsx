import { useQueryClient } from '@tanstack/react-query';
import { useEffect, useId, useRef, useState, type SyntheticEvent } from 'react';
import { Navigate, useNavigate, useSearchParams } from 'react-router';
import { ApiError, NetworkError, verifyToken } from '../api/client';
import { devTokenPrefill, safeNext, storeToken } from '../auth/token';
import { useAuthToken, useSignedOutReason } from '../auth/useAuth';
import { ThemeToggle } from '../components/ThemeToggle';

type Failure = { kind: 'rejected' } | { kind: 'malformed' } | { kind: 'unreachable' } | { kind: 'other'; message: string };

/** Printable ASCII without spaces: anything else cannot travel in an Authorization header. */
const TOKEN_SHAPE = /^[\x21-\x7E]+$/;

function failureText(failure: Failure): string {
  switch (failure.kind) {
    case 'rejected':
      return "The API didn't accept that token. Check it against FLOWYARD_API_TOKEN and try again.";
    case 'malformed':
      return 'A token is one line of letters, digits and symbols, without spaces.';
    case 'unreachable':
      return "Couldn't reach the API. It may still be starting.";
    case 'other':
      return failure.message;
  }
}

export function SignInPage() {
  const token = useAuthToken();
  const reason = useSignedOutReason();
  const [params] = useSearchParams();
  const next = safeNext(params.get('next'));
  const navigate = useNavigate();
  const client = useQueryClient();
  const [value, setValue] = useState(devTokenPrefill);
  const [reveal, setReveal] = useState(false);
  const [busy, setBusy] = useState(false);
  const [failure, setFailure] = useState<Failure | null>(null);
  const inputRef = useRef<HTMLInputElement>(null);
  const fieldId = useId();
  const hintId = useId();
  const errorId = useId();

  useEffect(() => {
    inputRef.current?.focus();
  }, []);

  if (token && !busy) return <Navigate to={next} replace />;

  const submit = async (event: SyntheticEvent<HTMLFormElement>) => {
    event.preventDefault();
    const candidate = value.trim();
    if (!candidate) {
      inputRef.current?.focus();
      return;
    }
    if (!TOKEN_SHAPE.test(candidate)) {
      setFailure({ kind: 'malformed' });
      inputRef.current?.focus();
      return;
    }
    setBusy(true);
    setFailure(null);
    try {
      await verifyToken(candidate);
      // Nothing from a previous session may show under the new one.
      client.clear();
      storeToken(candidate);
      void navigate(next, { replace: true });
    } catch (error) {
      if (error instanceof ApiError && error.status === 401) setFailure({ kind: 'rejected' });
      else if (error instanceof NetworkError) setFailure({ kind: 'unreachable' });
      else if (error instanceof ApiError) setFailure({ kind: 'other', message: `The API answered ${error.status}. Try again in a moment.` });
      else setFailure({ kind: 'other', message: 'Something went wrong. Try again.' });
      setBusy(false);
      inputRef.current?.select();
    }
  };

  const invalid = failure?.kind === 'rejected' || failure?.kind === 'malformed';

  return (
    <div className="signin">
      <div className="signin__corner">
        <ThemeToggle />
      </div>
      <main className="signin__main">
        <section className="card signin__card" aria-labelledby="signin-title">
          <span className="brand disp signin__brand" aria-label="Flowyard">
            flowyard<span className="brand__dot" aria-hidden="true" />
          </span>
          <div className="signin__intro">
            <h1 id="signin-title" className="disp signin__title">
              Sign in
            </h1>
            <p>
              Paste the operator token. It is set on the server as <code className="mono">FLOWYARD_API_TOKEN</code>; ask whoever
              runs this Flowyard if you don't have it.
            </p>
          </div>

          {reason === 'rejected' && !failure && (
            <div className="banner banner--warn" role="status">
              Your session ended because the API stopped accepting the token. Sign in again to carry on.
            </div>
          )}

          <form className="signin__form" onSubmit={(e) => void submit(e)} noValidate>
            <div className="field">
              <label htmlFor={fieldId} className="field__label">
                Operator token
              </label>
              <div className={`field__control${invalid ? ' field__control--invalid' : ''}`}>
                <input
                  ref={inputRef}
                  id={fieldId}
                  name="token"
                  type={reveal ? 'text' : 'password'}
                  className="mono"
                  value={value}
                  onChange={(e) => {
                    setValue(e.target.value);
                    if (failure) setFailure(null);
                  }}
                  autoComplete="off"
                  autoCapitalize="off"
                  spellCheck={false}
                  aria-invalid={invalid || undefined}
                  aria-describedby={failure ? `${errorId} ${hintId}` : hintId}
                  disabled={busy}
                />
                <button
                  type="button"
                  className="field__reveal"
                  aria-pressed={reveal}
                  aria-controls={fieldId}
                  onClick={() => {
                    setReveal((r) => !r);
                  }}
                >
                  {reveal ? 'Hide' : 'Show'}
                </button>
              </div>
              {failure && (
                <p id={errorId} className="field__error" role="alert">
                  {failureText(failure)}
                </p>
              )}
              <p id={hintId} className="field__hint">
                Kept in this tab only and forgotten when you close it.
              </p>
            </div>
            <button type="submit" className="btn primary signin__submit" disabled={busy}>
              {busy ? 'Checking…' : 'Sign in'}
            </button>
          </form>
        </section>
      </main>
    </div>
  );
}
