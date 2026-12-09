import { useId, useState } from 'react';
import { Icon } from '../../components/icons';
import { copyText } from './clipboard';
import { nodeExample, shellExample } from './signing';

type Lang = 'shell' | 'node';

/** How a sender signs a request: HMAC-SHA256 over timestamp + "." + body, in shell and in Node. */
export function SigningExample({ url }: { url: string }) {
  const [lang, setLang] = useState<Lang>('shell');
  const [copied, setCopied] = useState(false);
  const panelId = useId();
  const code = lang === 'shell' ? shellExample(url) : nodeExample(url);
  return (
    <section className="card tg-panel" aria-label="Signing example">
      <div className="tg-panel__head">
        <span className="label">Signing a request</span>
        <span className="sub">
          HMAC-SHA256 over <span className="mono">timestamp + "." + body</span>
        </span>
      </div>
      <div className="tg-tabs" role="tablist" aria-label="Language">
        {(['shell', 'node'] as const).map((l) => (
          <button
            key={l}
            type="button"
            role="tab"
            aria-selected={lang === l}
            aria-controls={panelId}
            onClick={() => {
              setLang(l);
              setCopied(false);
            }}
          >
            {l === 'shell' ? 'Shell' : 'Node'}
          </button>
        ))}
        <span className="grow" />
        <button
          type="button"
          className="tg-tabs__copy"
          onClick={() => {
            void copyText(code).then(setCopied);
          }}
        >
          <Icon name="copy" size={14} />
          {copied ? 'Copied' : 'Copy'}
        </button>
      </div>
      <pre id={panelId} role="tabpanel" className="tg-code" data-testid="signing-example">
        {code}
      </pre>
      <p className="tg-note">
        Timestamps more than 5 minutes off are refused. Sending the same request again answers with the first result and
        starts nothing new; several <span className="mono">v1=</span> values, comma-separated, are accepted while a secret
        rotates.
      </p>
    </section>
  );
}
