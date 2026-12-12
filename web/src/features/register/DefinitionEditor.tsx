import { useImperativeHandle, useLayoutEffect, useMemo, useRef, useState, type ClipboardEvent, type Ref } from 'react';
import type { DefinitionFormat } from '../definition/format';
import { FORMAT_LABEL } from '../definition/format';
import { offsetOf, type LineMark } from './marks';

export interface EditorHandle {
  /** Scrolls the line into view and puts the caret on it (on the column when given). */
  jumpTo: (line: number, column?: number) => void;
}

const LINE = 20;
const MIN_LINES = 16;

/**
 * The definition editor: a plain textarea over a gutter, line marks and wavy underlines. Nothing is coloured while
 * typing; the marks belong to the text they were made for and the page drops them on the first edit.
 */
export function DefinitionEditor({
  value,
  onChange,
  format,
  marks,
  readOnly,
  onPaste,
  handle,
}: {
  value: string;
  onChange: (text: string) => void;
  format: DefinitionFormat;
  marks: readonly LineMark[];
  readOnly: boolean;
  onPaste?: (pasted: string) => void;
  handle?: Ref<EditorHandle>;
}) {
  const area = useRef<HTMLTextAreaElement>(null);
  const under = useRef<HTMLDivElement>(null);
  // Escape lets the next Tab leave the editor instead of indenting.
  const escaped = useRef(false);
  // Height of a horizontal scrollbar, added below the last line so the scrollbar never covers it.
  const [bar, setBar] = useState(0);
  const lines = useMemo(() => value.split('\n'), [value]);
  const bad = useMemo(() => new Set(marks.map((m) => m.line)), [marks]);
  const rows = Math.max(MIN_LINES, lines.length);

  // Measured when the text changes and when the editor is resized (a narrower editor may need the scrollbar).
  useLayoutEffect(() => {
    const el = area.current;
    if (!el) return undefined;
    const measure = () => {
      setBar(Math.max(0, el.offsetHeight - el.clientHeight));
    };
    measure();
    if (typeof ResizeObserver === 'undefined') return undefined;
    const observer = new ResizeObserver(measure);
    observer.observe(el);
    return () => {
      observer.disconnect();
    };
  }, [value]);

  useImperativeHandle(
    handle,
    () => ({
      jumpTo: (line, column) => {
        const el = area.current;
        if (!el) return;
        el.focus({ preventScroll: true });
        const at = offsetOf(el.value, line, column);
        el.setSelectionRange(at, at);
        const rect = el.getBoundingClientRect();
        const top = window.scrollY + rect.top + (line - 1) * LINE;
        window.scrollTo({ top: Math.max(0, top - window.innerHeight / 3), behavior: 'smooth' });
        // Long lines scroll sideways: bring the column into view.
        if (column !== undefined) {
          const x = (column - 1) * 7.5;
          if (x < el.scrollLeft || x > el.scrollLeft + el.clientWidth - 40) el.scrollLeft = Math.max(0, x - el.clientWidth / 2);
        }
      },
    }),
    [],
  );

  return (
    <div className={readOnly ? 'editor editor--busy' : 'editor'}>
      <div className="editor__gutter" aria-hidden="true">
        {lines.map((_, i) => (
          <span key={i} className={bad.has(i + 1) ? 'bad' : undefined}>
            {i + 1}
          </span>
        ))}
      </div>
      <div className="editor__area">
        <div className="editor__marks" aria-hidden="true">
          {marks.map((m) => (
            <span key={m.line} style={{ top: (m.line - 1) * LINE }} />
          ))}
        </div>
        <div className="editor__under" aria-hidden="true">
          <div ref={under}>
          {marks
            .filter((m) => m.end > m.start)
            .map((m) => {
              const text = lines[m.line - 1] ?? '';
              return (
                <div key={m.line} style={{ top: (m.line - 1) * LINE }}>
                  {text.slice(0, m.start)}
                  <u>{text.slice(m.start, m.end)}</u>
                </div>
              );
            })}
          </div>
        </div>
        <textarea
          ref={area}
          value={value}
          readOnly={readOnly}
          spellCheck={false}
          autoCapitalize="off"
          autoComplete="off"
          aria-label={`Definition ${FORMAT_LABEL[format]}`}
          placeholder={format === 'json' ? 'Paste a definition as JSON, or switch to YAML.' : 'Paste a definition as YAML, or switch to JSON.'}
          rows={rows}
          style={{ height: rows * LINE + bar }}
          onChange={(e) => {
            onChange(e.target.value);
          }}
          onPaste={(e: ClipboardEvent<HTMLTextAreaElement>) => {
            onPaste?.(e.clipboardData.getData('text/plain'));
          }}
          onScroll={(e) => {
            const el = e.currentTarget;
            // The textarea is as tall as its text: it scrolls sideways only, so the gutter and marks stay in line.
            if (el.scrollTop !== 0) el.scrollTop = 0;
            if (under.current) under.current.style.transform = `translateX(${String(-el.scrollLeft)}px)`;
          }}
          onKeyDown={(e) => {
            if (e.key === 'Escape') {
              escaped.current = true;
              return;
            }
            const leave = escaped.current;
            escaped.current = false;
            // Tab indents instead of leaving the editor; Escape then Tab moves focus on, Shift+Tab always moves back.
            if (e.key === 'Tab' && !e.shiftKey && !readOnly && !leave) {
              e.preventDefault();
              const el = e.currentTarget;
              const { selectionStart, selectionEnd } = el;
              onChange(`${value.slice(0, selectionStart)}  ${value.slice(selectionEnd)}`);
              requestAnimationFrame(() => {
                el.selectionStart = el.selectionEnd = selectionStart + 2;
              });
            }
          }}
        />
      </div>
    </div>
  );
}
