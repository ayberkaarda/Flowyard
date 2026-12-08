import type { ReactNode } from 'react';
import type { WorkflowDefinition } from '../../api/types';
import { compactJson } from '../../components/json';
import { Icon } from '../../components/icons';
import { fanOutTemplates } from './fanOuts';

/** Marks `${item…}` and `${index}` in a template's input so the substituted parts stand out. */
function marked(text: string): ReactNode[] {
  return text.split(/(\$\{[^}]*\})/g).map((part, i) =>
    i % 2 === 1 ? (
      <span key={i} className="tpl">
        {part}
      </span>
    ) : (
      part
    ),
  );
}

/** The definition's fan-out templates in words: what runs per item, from where, and who waits. */
export function FanOutTemplates({ definition }: { definition: WorkflowDefinition }) {
  const templates = fanOutTemplates(definition);
  if (templates.length === 0) return null;
  return (
    <section aria-label="Fan-outs" style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
      <h3 className="panel-title">{templates.length === 1 ? 'Fan-out' : `Fan-outs · ${String(templates.length)}`}</h3>
      <ul className="fanlist">
        {templates.map((t) => (
          <li key={t.key} data-testid="fan-out-template">
            <span className="fanlist__icon" aria-hidden="true">
              <Icon name="fan" size={18} strokeWidth={2} />
            </span>
            <div className="fanlist__body">
              <div className="fanlist__head">
                <b className="fanlist__key">{t.key}</b>
                runs <span className="mono">{t.handler}</span> once per item of <b>{t.from}</b> at <span className="mono">{t.path}</span>, up to{' '}
                {t.maxItems}
              </div>
              <div className="fanlist__meta">
                {t.joins.length > 0 ? `Joined by ${t.joins.join(', ')}` : 'No task waits for it'}
                {t.maxAttempts ? ` · ${String(t.maxAttempts)} ${t.maxAttempts === 1 ? 'attempt' : 'attempts'} per item` : ''}
              </div>
              {t.input !== undefined && <code className="fanlist__tpl">{marked(compactJson(t.input))}</code>}
            </div>
          </li>
        ))}
      </ul>
    </section>
  );
}
