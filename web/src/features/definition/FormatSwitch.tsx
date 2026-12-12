import { FORMAT_LABEL, type DefinitionFormat } from './format';

const FORMATS: DefinitionFormat[] = ['json', 'yaml'];

/** The JSON / YAML segmented control. */
export function FormatSwitch({
  value,
  onChange,
  label = 'Format',
  disabled = false,
}: {
  value: DefinitionFormat;
  onChange: (format: DefinitionFormat) => void;
  label?: string;
  disabled?: boolean;
}) {
  return (
    <div className="seg seg--format" role="group" aria-label={label}>
      {FORMATS.map((format) => (
        <button
          key={format}
          type="button"
          aria-pressed={value === format}
          disabled={disabled}
          onClick={() => {
            if (format !== value) onChange(format);
          }}
        >
          {FORMAT_LABEL[format]}
        </button>
      ))}
    </div>
  );
}
