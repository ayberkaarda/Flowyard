import { useEffect, useId, useState } from 'react';
import { Icon } from '../../components/icons';
import { copyText } from './clipboard';
import { Dialog } from './Dialog';
import { browserZone, zoneDayTime } from './time';

/**
 * The one moment a webhook secret is visible: after creation and after a rotation. It cannot be
 * dismissed until the user says they stored it, and leaving the page meanwhile asks first.
 */
export function SecretDialog({
  title,
  secret,
  revision,
  previousValidUntil,
  doneLabel = 'Done',
  onDone,
}: {
  title: string;
  secret: string;
  revision?: number;
  /** undefined: a new trigger (no previous secret); null: a recovery rotation (no grace). */
  previousValidUntil?: string | null;
  doneLabel?: string;
  onDone: () => void;
}) {
  const [stored, setStored] = useState(false);
  const [copied, setCopied] = useState<'yes' | 'no' | null>(null);
  const checkId = useId();

  useEffect(() => {
    const warn = (e: BeforeUnloadEvent) => {
      e.preventDefault();
    };
    window.addEventListener('beforeunload', warn);
    return () => {
      window.removeEventListener('beforeunload', warn);
    };
  }, []);

  return (
    <Dialog title={title} onClose={null} testId="secret-dialog">
      <div className="tg-secret">
        <code data-testid="secret-value">{secret}</code>
        <button
          type="button"
          className="btn primary tg-btn-sm"
          onClick={() => {
            void copyText(secret).then((ok) => {
              setCopied(ok ? 'yes' : 'no');
            });
          }}
        >
          <Icon name="copy" size={14} />
          {copied === 'yes' ? 'Copied' : 'Copy'}
        </button>
      </div>
      {copied === 'no' && <p className="field__hint">The browser didn't allow copying. Select the secret and copy it by hand.</p>}
      <div className="banner banner--warn">
        <Icon name="warning" size={16} strokeWidth={1.8} />
        <span>This is the only time it is shown. Flowyard keeps it encrypted and can't show it again.</span>
      </div>
      {previousValidUntil !== undefined && (
        <p className={previousValidUntil === null ? 'banner banner--error' : 'muted'} style={{ fontSize: 13.5 }}>
          {revision !== undefined && <>Revision {revision}. </>}
          {previousValidUntil === null
            ? 'No grace: the previous secret was unreadable, so only this new one works from now on.'
            : `The previous secret is still accepted until ${zoneDayTime(previousValidUntil, browserZone())}.`}
        </p>
      )}
      <div className="actions" style={{ alignItems: 'center' }}>
        <label className="tg-check" htmlFor={checkId}>
          <input
            id={checkId}
            type="checkbox"
            checked={stored}
            onChange={(e) => {
              setStored(e.target.checked);
            }}
          />
          I've stored the secret
        </label>
        <span className="grow" />
        <button type="button" className="btn primary" disabled={!stored} onClick={onDone}>
          {doneLabel}
        </button>
      </div>
    </Dialog>
  );
}
