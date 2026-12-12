import { useMemo } from 'react';
import type { WorkflowDefinition } from '../../api/types';
import { Icon } from '../../components/icons';
import { useToast } from '../../components/toastContext';
import { Skeleton } from '../../components/ui';
import { FanOutTemplates } from '../workflows/FanOutTemplates';
import { definitionFile, definitionName, saveFile, storedValue } from './exportDefinition';
import { FORMAT_LABEL, downloadName, useDefinitionFormat } from './format';
import { FormatSwitch } from './FormatSwitch';
import { highlightLine } from './highlight';
import { ScrollCode } from './ScrollCode';
import { renderDefinition } from './text';
import { useYamlSdk } from './useYamlSdk';

/**
 * A stored version on the Workflows page: the format switch, Copy and Download above the code they act on, all
 * from the API's exact text.
 */
export function StoredDefinition({
  name,
  version,
  definition,
  definitionText,
}: {
  name: string;
  version: number | null;
  definition: WorkflowDefinition | undefined;
  definitionText: string | null | undefined;
}) {
  const [format, setFormat] = useDefinitionFormat();
  const { yaml, failed } = useYamlSdk(format === 'yaml');
  const toast = useToast();
  const value = useMemo(() => (definition === undefined ? null : storedValue(definitionText, definition)), [definition, definitionText]);
  const text = useMemo(() => (value === null ? null : renderDefinition(value, format, yaml)), [value, format, yaml]);
  const ready = text !== null && version !== null;
  // Files are named after the stored definition's own name, as the API sent it.
  const fileBase = definitionName(value, name);
  const fileName = downloadName(fileBase, version ?? 0, format);

  return (
    <div className="stored">
      <div className="stored__bar">
        <h3 className="panel-title">Definition · v{version ?? ''}</h3>
        <div className="stored__tools">
          <FormatSwitch value={format} onChange={setFormat} label="Definition format" disabled={definition === undefined} />
          <div className="stored__actions">
            <button
              type="button"
              className="btn btn--compact"
              disabled={!ready}
              onClick={() => {
                if (text === null || version === null) return;
                void navigator.clipboard
                  .writeText(text)
                  .then(() => {
                    toast.show({ tone: 'success', message: `Copied ${name} v${version} as ${FORMAT_LABEL[format]}.` });
                  })
                  .catch(() => undefined);
              }}
            >
              <Icon name="copy" size={15} strokeWidth={1.6} />
              Copy
            </button>
            <button
              type="button"
              className="btn btn--compact"
              disabled={!ready}
              title={fileName}
              onClick={() => {
                if (value === null || version === null) return;
                const file = definitionFile(value, fileBase, version, format, yaml);
                if (!file) return;
                saveFile(file.fileName, file.text, file.type);
                toast.show({ tone: 'success', message: `Downloaded ${file.fileName}.` });
              }}
            >
              <Icon name="download" size={15} />
              Download
            </button>
          </div>
        </div>
      </div>
      {definition === undefined ? (
        <>
          <Skeleton width="70%" height={14} />
          <Skeleton width="100%" height={200} radius={12} />
        </>
      ) : (
        <>
          <p className="faint stored__note">
            Stored form, with defaults filled in<span className="stored__long">, so it is longer than the source it was registered from</span>.
          </p>
          <FanOutTemplates definition={definition} />
          {text !== null ? (
            <ScrollCode
              text={text}
              label={`Definition of ${name} version ${version ?? ''}`}
              maxHeight={600}
              highlight={(line) => highlightLine(line, format)}
            />
          ) : value === null ? (
            <p className="faint">The stored definition couldn&apos;t be read.</p>
          ) : failed ? (
            <p className="faint">The YAML view didn&apos;t load. Switch to JSON, or reload the page.</p>
          ) : (
            <Skeleton width="100%" height={200} radius={12} />
          )}
        </>
      )}
    </div>
  );
}
