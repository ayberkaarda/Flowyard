/**
 * JSON handled as text, so numbers keep their exact literals (9007199254740993 stays itself):
 * the re-run request is hashed from the exact value sent (ADR 0009), and a round trip through
 * JavaScript numbers would change it.
 */

const WS = new Set([' ', '\t', '\n', '\r']);

/** Index just past the JSON value starting at `i` (whitespace before it skipped), or -1. */
function skipValue(text: string, start: number): number {
  let i = start;
  while (i < text.length && WS.has(text.charAt(i))) i++;
  const c = text.charAt(i);
  if (c === '"') {
    i++;
    while (i < text.length) {
      const ch = text.charAt(i);
      if (ch === '\\') i += 2;
      else if (ch === '"') return i + 1;
      else i++;
    }
    return -1;
  }
  if (c === '{' || c === '[') {
    let depth = 0;
    let inString = false;
    for (; i < text.length; i++) {
      const ch = text.charAt(i);
      if (inString) {
        if (ch === '\\') i++;
        else if (ch === '"') inString = false;
      } else if (ch === '"') inString = true;
      else if (ch === '{' || ch === '[') depth++;
      else if (ch === '}' || ch === ']') {
        depth--;
        if (depth === 0) return i + 1;
      }
    }
    return -1;
  }
  while (i < text.length && !WS.has(text.charAt(i)) && !',}]'.includes(text.charAt(i))) i++;
  return i > start ? i : -1;
}

/** The exact text of top-level member `key` of a JSON object, or null when absent or not an object. */
export function rawMember(text: string, key: string): string | null {
  let i = 0;
  while (i < text.length && WS.has(text.charAt(i))) i++;
  if (text.charAt(i) !== '{') return null;
  i++;
  for (;;) {
    while (i < text.length && (WS.has(text.charAt(i)) || text.charAt(i) === ',')) i++;
    if (i >= text.length || text.charAt(i) === '}') return null;
    const keyEnd = skipValue(text, i);
    if (keyEnd < 0) return null;
    let name: unknown;
    try {
      name = JSON.parse(text.slice(i, keyEnd)) as unknown;
    } catch {
      return null;
    }
    i = keyEnd;
    while (i < text.length && WS.has(text.charAt(i))) i++;
    if (text.charAt(i) !== ':') return null;
    i++;
    while (i < text.length && WS.has(text.charAt(i))) i++;
    const valueEnd = skipValue(text, i);
    if (valueEnd < 0) return null;
    if (name === key) return text.slice(i, valueEnd);
    i = valueEnd;
  }
}

/** Indents JSON text two spaces per level without touching any literal. */
export function formatJson(text: string): string {
  let out = '';
  let depth = 0;
  const pad = () => '\n' + '  '.repeat(depth);
  for (let i = 0; i < text.length; i++) {
    const c = text.charAt(i);
    if (c === '"') {
      const end = skipValue(text, i);
      if (end < 0) return text;
      out += text.slice(i, end);
      i = end - 1;
    } else if (WS.has(c)) {
      continue;
    } else if (c === '{' || c === '[') {
      let j = i + 1;
      while (j < text.length && WS.has(text.charAt(j))) j++;
      const close = c === '{' ? '}' : ']';
      if (text.charAt(j) === close) {
        out += c + close;
        i = j;
      } else {
        depth++;
        out += c + pad();
      }
    } else if (c === '}' || c === ']') {
      depth = Math.max(0, depth - 1);
      out += pad() + c;
    } else if (c === ',') {
      out += ',' + pad();
    } else if (c === ':') {
      out += ': ';
    } else {
      out += c;
    }
  }
  return out;
}
