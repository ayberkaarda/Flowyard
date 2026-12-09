import { useId, useRef, useState } from 'react';
import { Link, useNavigate } from 'react-router';
import { ApiError } from '../../api/client';
import { describeError } from '../../api/errors';
import { useDeleteTrigger, useFireTrigger, useRotateSecret } from '../../api/triggerQueries';
import type { FireResult, SecretResult, Trigger } from '../../api/triggers';
import { Icon } from '../../components/icons';
import { useToast } from '../../components/toastContext';
import { shortId } from '../../domain/format';
import { Dialog } from './Dialog';
import { parseParams } from './form';
import { NavigationGuard } from './NavigationGuard';
import { SecretDialog } from './SecretDialog';
import { browserZone, zoneDayTime } from './time';

/** "Fire now": one run at once, optional params merged over the trigger's. Works while paused. */
export function FireNowPanel({ trigger, onClose }: { trigger: Trigger; onClose: () => void }) {
  const fire = useFireTrigger(trigger.id);
  const toast = useToast();
  const [text, setText] = useState('');
  const [error, setError] = useState<string | null>(null);
  const [result, setResult] = useState<FireResult | null>(null);
  const fieldId = useId();
  const parsed = text.trim() ? parseParams(text) : null;
  const paramsError = parsed && 'error' in parsed ? parsed.error : null;

  return (
    <section className="tg-fire" aria-label="Fire now" data-testid="fire-now-panel">
      <div className="tg-fire__head">
        <h2 className="disp">Fire {trigger.name} now</h2>
        <span className="muted">
          {trigger.enabled
            ? 'Starts one run at once. The schedule and its next fire time stay as they are.'
            : 'The trigger is paused; firing by hand still starts one run, and it stays paused.'}
        </span>
      </div>
      <div className="tg-fire__body">
        <div className="field">
          <label className="field__label" htmlFor={fieldId}>
            Params for this run <span className="faint">(optional, merged over the trigger's params)</span>
          </label>
          <textarea
            id={fieldId}
            className={`tg-json${paramsError ? ' tg-json--invalid' : ''}`}
            rows={4}
            spellCheck={false}
            placeholder='{ "date": "2026-12-08" }'
            value={text}
            onChange={(e) => {
              setText(e.target.value);
            }}
          />
          {paramsError && <span className="field__error">{paramsError}</span>}
        </div>
        <div className="tg-fire__side">
          {result && (
            <div className={result.firing.outcome === 'FAILED' ? 'banner banner--error' : 'banner tg-banner-info'} role="status" data-testid="fire-result">
              {result.run ? (
                <span>
                  Started <Link to={`/runs/${result.run.id}`}>run {shortId(result.run.id)}</Link>.
                </span>
              ) : (
                <span>No run started: {result.firing.reason ?? 'run creation failed'}.</span>
              )}
            </div>
          )}
          {error && (
            <div className="banner banner--error" role="alert">
              {error}
            </div>
          )}
          <div className="actions actions--end">
            <button type="button" className="btn ghost" onClick={onClose}>
              Not now
            </button>
            <button
              type="button"
              className="btn primary"
              disabled={fire.isPending || !!paramsError}
              onClick={() => {
                setError(null);
                const params = parsed && 'value' in parsed ? parsed.value : null;
                fire.mutate(params, {
                  onSuccess: (r) => {
                    setResult(r);
                    if (r.run) {
                      toast.show({
                        tone: 'success',
                        message: `${trigger.name} fired: run ${shortId(r.run.id)} started.`,
                        action: { label: 'Open run', to: `/runs/${r.run.id}` },
                      });
                    }
                  },
                  onError: (e) => {
                    setError(
                      e instanceof ApiError && e.status === 503
                        ? 'The trigger is busy (another firing holds it). Try again in a moment.'
                        : describeError(e),
                    );
                  },
                });
              }}
            >
              <Icon name="play" size={14} />
              {fire.isPending ? 'Firing…' : trigger.enabled ? 'Fire now' : 'Fire now (paused)'}
            </button>
          </div>
        </div>
      </div>
    </section>
  );
}

/** Delete, confirmed by typing the trigger's name. */
export function DeleteTriggerButton({ trigger }: { trigger: Trigger }) {
  const [open, setOpen] = useState(false);
  const [typed, setTyped] = useState('');
  const [error, setError] = useState<string | null>(null);
  const remove = useDeleteTrigger();
  const navigate = useNavigate();
  const toast = useToast();
  const inputId = useId();
  const close = () => {
    if (remove.isPending) return;
    setOpen(false);
    setTyped('');
    setError(null);
  };
  return (
    <>
      <button
        type="button"
        className="btn danger"
        aria-haspopup="dialog"
        onClick={() => {
          setOpen(true);
        }}
      >
        Delete
      </button>
      {open && (
        <Dialog title={`Delete ${trigger.name}?`} role="alertdialog" onClose={close}>
          <div className="modal__body">
            <p className="muted">It stops firing at once. Its firing history is deleted with it; the runs it started stay.</p>
            <div className="field">
              <label className="field__label" htmlFor={inputId}>
                Type <span className="mono">{trigger.name}</span> to confirm
              </label>
              <input
                id={inputId}
                className="tg-input mono"
                autoComplete="off"
                spellCheck={false}
                value={typed}
                onChange={(e) => {
                  setTyped(e.target.value);
                }}
              />
            </div>
          </div>
          {error && (
            <div className="banner banner--error" role="alert">
              {error}
            </div>
          )}
          <div className="actions actions--end">
            <button type="button" className="btn ghost" onClick={close} disabled={remove.isPending}>
              Keep it
            </button>
            <button
              type="button"
              className="btn destructive"
              disabled={typed !== trigger.name || remove.isPending}
              onClick={() => {
                remove.mutate(trigger.id, {
                  onSuccess: () => {
                    toast.show({ tone: 'success', message: `${trigger.name} deleted.` });
                    void navigate('/triggers');
                  },
                  onError: (e) => {
                    setError(describeError(e));
                  },
                });
              }}
            >
              {remove.isPending ? 'Deleting…' : 'Delete trigger'}
            </button>
          </div>
        </Dialog>
      )}
    </>
  );
}

/** Rotate a webhook secret: confirm, then show the new one once. */
export function RotateSecretButton({ trigger }: { trigger: Trigger }) {
  const [step, setStep] = useState<'idle' | 'confirm'>('idle');
  const [graceUntil, setGraceUntil] = useState('');
  const [secret, setSecret] = useState<SecretResult | null>(null);
  const [error, setError] = useState<string | null>(null);
  const rotate = useRotateSecret(trigger.id);
  const toast = useToast();
  const triggerRef = useRef<HTMLButtonElement>(null);
  const hook = trigger.webhook;
  const off = hook?.available === false;
  const zone = browserZone();
  const close = () => {
    setStep('idle');
    setError(null);
    requestAnimationFrame(() => triggerRef.current?.focus());
  };
  return (
    <>
      <button
        ref={triggerRef}
        type="button"
        className="btn"
        disabled={off}
        title={off ? 'Webhooks are off on this deployment.' : undefined}
        onClick={() => {
          setGraceUntil(new Date(Date.now() + 24 * 3600_000).toISOString());
          setStep('confirm');
        }}
      >
        <Icon name="refresh" size={14} />
        Rotate secret
      </button>
      {step === 'confirm' && (
        <Dialog title={`Rotate the secret of ${trigger.name}?`} role="alertdialog" onClose={rotate.isPending ? null : close}>
          <p className="muted">
            {hook?.secretReadable === false
              ? 'The current secret is unreadable, so this is a recovery rotation: the new secret works at once and nothing else does.'
              : `A new secret is made and shown once. Requests signed with the current one are still accepted for 24 hours (until about ${zoneDayTime(graceUntil, zone)}), so the sender can switch.`}
          </p>
          {error && (
            <div className="banner banner--error" role="alert">
              {error}
            </div>
          )}
          <div className="actions actions--end">
            <button type="button" className="btn ghost" onClick={close} disabled={rotate.isPending}>
              Keep the current secret
            </button>
            <button
              type="button"
              className="btn primary"
              disabled={rotate.isPending}
              onClick={() => {
                setError(null);
                rotate.mutate(
                  (r) => {
                    setSecret(r);
                  },
                  {
                    onSuccess: () => {
                      setStep('idle');
                    },
                    onError: (e) => {
                      setError(describeError(e));
                    },
                  },
                );
              }}
            >
              {rotate.isPending ? 'Rotating…' : 'Rotate secret'}
            </button>
          </div>
        </Dialog>
      )}
      <NavigationGuard
        active={rotate.isPending || secret !== null}
        onBlocked={() => {
          toast.show({ tone: 'error', key: 'secret-guard', sticky: false, message: 'Copy the secret and confirm before leaving: it is shown only once.' });
        }}
      />
      {secret && (
        <SecretDialog
          title="Copy the new secret now."
          secret={secret.secret}
          revision={secret.secretRevision}
          previousValidUntil={secret.previousSecretValidUntil}
          onDone={() => {
            setSecret(null);
            requestAnimationFrame(() => triggerRef.current?.focus());
          }}
        />
      )}
    </>
  );
}
