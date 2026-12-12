/** One problem found while compiling or building a definition, in the shape of the API's violations. */
export interface Problem {
  readonly code: string;
  /** Path in the API's syntax: `tasks[2].input.items[0]`, `scheduling.tenant`, `""` for the root. */
  readonly path: string;
  readonly message: string;
  /** 1-based position in the source, when the source has positions (YAML and JSON). */
  readonly line?: number;
  readonly column?: number;
}

/** Thrown when a source cannot be compiled or a workflow cannot be built; carries every problem found. */
export class CompileError extends Error {
  readonly problems: readonly Problem[];

  constructor(problems: readonly Problem[]) {
    super(problems.map(formatProblem).join('\n'));
    this.name = 'CompileError';
    this.problems = problems;
  }
}

/** `line:column CODE path: message`, without the position when there is none. */
export function formatProblem(p: Problem): string {
  const at = p.line === undefined ? '' : `${String(p.line)}:${String(p.column ?? 1)} `;
  const path = p.path === '' ? '' : `${p.path}: `;
  return `${at}${p.code} ${path}${p.message}`;
}
