/** A JSON number literal the builder cannot represent as a JavaScript number; see {@link exact}. */
export class Exact {
  readonly literal: string;

  constructor(literal: string) {
    this.literal = literal;
  }
}

/** Writes `literal` as it is, for numbers beyond `Number.isSafeInteger` or with more digits than a double holds. */
export function exact(literal: string): Exact {
  return new Exact(literal);
}

/** A fan-out placeholder or template string, written as its `${...}` text; see {@link item}, {@link index}, {@link text}. */
export class Template {
  readonly text: string;

  constructor(text: string) {
    this.text = text;
  }

  toString(): string {
    return this.text;
  }
}

/** A JSON value as the builder takes it. */
export type Json = null | boolean | number | string | Exact | readonly Json[] | { readonly [key: string]: Json };

/** A JSON value inside a fan-out's input, where placeholders are allowed. */
export type TemplateJson = null | boolean | number | string | Exact | Template | readonly TemplateJson[]
  | { readonly [key: string]: TemplateJson };

/** A string written as it is, even inside a fan-out's input, where `${` is otherwise refused: `$${` is written for `${`. */
export function literal(s: string): Template {
  return new Template(escapeTemplate(s));
}

const MEMBER = /^[A-Za-z0-9_-]{1,64}$/;

/** `${item}` (the whole item) or `${item.a.b}`; the item's value keeps its JSON type when it is the whole string. */
export function item(path?: string): Template {
  if (path === undefined || path === '') {
    return new Template('${item}');
  }
  const members = path.split('.');
  if (members.length > 8 || !members.every((m) => MEMBER.test(m))) {
    throw new Error(`item('${path}'): members match [A-Za-z0-9_-]{1,64}, at most 8`);
  }
  return new Template(`\${item.${path}}`);
}

/** `${index}`: the zero-based position of the item. */
export function index(): Template {
  return new Template('${index}');
}

/**
 * A string template: `` text`thumbs/${index()}-${item('name')}` `` is `"thumbs/${index}-${item.name}"`. Literal
 * text is escaped (`${` becomes `$${`); interpolated values must be placeholders, strings or numbers.
 */
/** `${` written as `$${` (a function replacement: in a replacement string, `$$` means one `$`). */
function escapeTemplate(s: string): string {
  return s.replaceAll('${', () => '$${');
}

export function text(strings: TemplateStringsArray, ...values: readonly (Template | string | number)[]): Template {
  let out = '';
  strings.forEach((s, i) => {
    out += escapeTemplate(s);
    if (i < values.length) {
      const v = values[i];
      out += v instanceof Template ? v.text : escapeTemplate(String(v));
    }
  });
  return new Template(out);
}

/** The idempotency key placeholders, for those who prefer names to `{runId}`. */
export const keys = {
  runId: '{runId}',
  workflow: '{workflow}',
  taskKey: '{taskKey}',
  index: '{index}',
} as const;
