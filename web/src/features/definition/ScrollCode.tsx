import { useCallback, useEffect, useRef, useState, type CSSProperties, type ReactNode } from 'react';
import { CodeView } from '../../components/CodeView';

/**
 * Code in a block of bounded height that scrolls inside itself; a fade at the bottom says there is more until the
 * end is reached.
 */
export function ScrollCode({
  text,
  label,
  maxHeight,
  highlight,
}: {
  text: string;
  label: string;
  maxHeight: number;
  highlight: (line: string) => ReactNode[];
}) {
  const wrap = useRef<HTMLDivElement>(null);
  const [more, setMore] = useState(false);
  const measure = useCallback(() => {
    const el = wrap.current?.firstElementChild;
    if (el) setMore(el.scrollTop + el.clientHeight < el.scrollHeight - 1);
  }, []);
  useEffect(() => {
    measure();
  }, [measure, text]);
  return (
    <div ref={wrap} className={more ? 'cwrap cwrap--fade' : 'cwrap'} style={{ '--code-max': `${maxHeight}px` } as CSSProperties} onScrollCapture={measure}>
      <CodeView text={text} label={label} highlight={highlight} />
    </div>
  );
}
