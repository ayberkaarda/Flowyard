import { writeFile } from 'node:fs/promises';
import { CompileError, type Problem } from '../errors.ts';
import { readJson } from '../json/read.ts';
import { locate } from '../json/source.ts';
import { type JsonValue, isNumber, isObject } from '../json/value.ts';
import { writeJson } from '../json/write.ts';
import { emitYaml } from '../yaml/emit.ts';
import { type Connection, ConnectionError, connection, request } from './http.ts';
import { type Loaded, SourceError, load } from './load.ts';

/** Where the CLI writes; injectable for tests. */
export interface Io {
  out(text: string): void;
  err(text: string): void;
  readonly env: NodeJS.ProcessEnv;
}

export const USAGE = `Usage:
  flowyard compile  <source> [-o out.json] [--compact] [--export name]
  flowyard validate <source> [--export name]
  flowyard register <source> [--dry-run] [--export name]
  flowyard export   <name> [--version n] [--format yaml|json]

Sources: .yaml, .yml, .json, .ts, .mts, .js, .mjs. Common options: --json (machine output), --token-file <path>,
--max-bytes <n>. Environment: FLOWYARD_URL (default http://localhost:8080), FLOWYARD_TOKEN, FLOWYARD_ALLOW_HTTP=1.
Exit codes: 0 success, 1 invalid definition, 2 usage, 3 connection or server error, 4 conflict (409) or too large (413).`;

interface Args {
  readonly command: string;
  readonly target: string;
  readonly options: Map<string, string | true>;
}

const VALUE_OPTIONS = new Set(['-o', '--export', '--version', '--format', '--token-file', '--max-bytes']);
const FLAG_OPTIONS = new Set(['--compact', '--dry-run', '--json']);

class UsageError extends Error {}

function parse(argv: readonly string[]): Args {
  const [command, ...rest] = argv;
  if (command === undefined || command === '-h' || command === '--help') {
    throw new UsageError('');
  }
  const options = new Map<string, string | true>();
  const positional: string[] = [];
  for (let i = 0; i < rest.length; i++) {
    const a = rest[i] ?? '';
    if (/^--token(?:=|$)/.test(a)) {
      throw new UsageError('there is no --token option, so the token never appears in a process list or shell '
        + 'history; set FLOWYARD_TOKEN or use --token-file');
    }
    if (VALUE_OPTIONS.has(a)) {
      const v = rest[++i];
      if (v === undefined) {
        throw new UsageError(`${a} needs a value`);
      }
      options.set(a, v);
    } else if (FLAG_OPTIONS.has(a)) {
      options.set(a, true);
    } else if (a.startsWith('-')) {
      throw new UsageError(`unknown option ${a}`);
    } else {
      positional.push(a);
    }
  }
  if (!['compile', 'validate', 'register', 'export'].includes(command)) {
    throw new UsageError(`unknown command ${command}`);
  }
  if (positional.length !== 1) {
    throw new UsageError(`${command} takes exactly one ${command === 'export' ? 'workflow name' : 'source file'}`);
  }
  return { command, target: positional[0] ?? '', options };
}

function str(args: Args, name: string): string | undefined {
  const v = args.options.get(name);
  return typeof v === 'string' ? v : undefined;
}

/** A response body as JSON, or undefined when it is not JSON (a proxy's page). */
function responseJson(body: string): JsonValue | undefined {
  try {
    return readJson(body).value;
  } catch {
    return undefined;
  }
}

/** A string member of an API response, or the fallback. */
function textOf(value: JsonValue | undefined, fallback: string): string {
  return typeof value === 'string' ? value : isNumber(value) ? value.literal : fallback;
}

/** A problem from the API, positioned through the source map when there is one. */
function positioned(problem: { code: string; path: string; message: string }, loaded: Loaded | undefined): Problem {
  const at = locate(loaded?.source, problem.path);
  return at === undefined ? problem : { ...problem, line: at.line, column: at.column };
}

/** The problems of an API error response: the violations, or the malformed-body detail as one problem. */
function apiProblems(body: string, loaded: Loaded | undefined): Problem[] {
  let parsed: JsonValue;
  try {
    parsed = readJson(body).value;
  } catch {
    return [{ code: 'API_ERROR', path: '', message: body.slice(0, 200) }];
  }
  if (!isObject(parsed)) {
    return [{ code: 'API_ERROR', path: '', message: body.slice(0, 200) }];
  }
  const violations = parsed.get('violations');
  if (Array.isArray(violations) && violations.length > 0) {
    return violations.filter(isObject).map((v) => positioned({
      code: textOf(v.get('code'), 'INVALID'),
      path: textOf(v.get('path'), ''),
      message: textOf(v.get('message'), ''),
    }, loaded));
  }
  const detail = textOf(parsed.get('detail') ?? parsed.get('title'), 'request refused');
  const m = /^([^\s:]+): (.*)$/s.exec(detail);
  return [positioned(m === null ? { code: 'MALFORMED_BODY', path: '', message: detail }
    : { code: 'MALFORMED_BODY', path: m[1] ?? '', message: m[2] ?? '' }, loaded)];
}

/** Exit code and message for a non-2xx status that is not a validation failure. */
function statusFailure(status: number, body: string): { code: number; message: string } {
  let detail = body.slice(0, 300);
  try {
    const v = readJson(body).value;
    if (isObject(v)) {
      detail = textOf(v.get('detail') ?? v.get('title'), detail);
    }
  } catch {
    // keep the raw text
  }
  if (status === 409 || status === 413) {
    return { code: 4, message: `${String(status)}: ${detail}${status === 409 ? ' (retrying is safe)' : ''}` };
  }
  return { code: 3, message: `${String(status)}: ${detail}` };
}

class Cli {
  private readonly io: Io;
  private readonly version: string;

  constructor(io: Io, version: string) {
    this.io = io;
    this.version = version;
  }

  private report(file: string, problems: readonly Problem[], json: boolean): void {
    if (json) {
      this.io.out(`${JSON.stringify({ ok: false, problems }, null, 2)}\n`);
      return;
    }
    for (const p of problems) {
      const at = p.line === undefined ? '' : `:${String(p.line)}:${String(p.column ?? 1)}`;
      const path = p.path === '' ? '' : `${p.path}: `;
      this.io.err(`${file}${at} ${p.code} ${path}${p.message}\n`);
    }
  }

  private async compile(args: Args): Promise<Loaded> {
    const maxBytes = str(args, '--max-bytes');
    const limits = maxBytes === undefined ? undefined : { maxBytes: Number(maxBytes), maxDepth: 64,
      maxNumberLength: 1000 };
    if (limits !== undefined && !(limits.maxBytes > 0)) {
      throw new UsageError('--max-bytes needs a positive number');
    }
    const exportName = str(args, '--export');
    return load(args.target, { ...(exportName === undefined ? {} : { exportName }),
      ...(limits === undefined ? {} : { limits }) });
  }

  private connect(args: Args): Connection {
    return connection(this.io.env, str(args, '--token-file'), (line) => { this.io.err(`${line}\n`); });
  }

  async run(argv: readonly string[]): Promise<number> {
    let args: Args;
    try {
      args = parse(argv);
    } catch (e) {
      if (e instanceof UsageError) {
        this.io.err(e.message === '' ? `${USAGE}\n` : `flowyard: ${e.message}\n\n${USAGE}\n`);
        return 2;
      }
      throw e;
    }
    const json = args.options.has('--json');
    try {
      switch (args.command) {
        case 'compile':
          return await this.compileCommand(args, json);
        case 'validate':
        case 'register':
          return await this.send(args, json);
        default:
          return await this.exportCommand(args, json);
      }
    } catch (e) {
      if (e instanceof CompileError) {
        this.report(args.target, e.problems, json);
        return 1;
      }
      if (e instanceof SourceError || e instanceof UsageError) {
        this.io.err(`flowyard: ${e.message}\n`);
        return 2;
      }
      if (e instanceof ConnectionError) {
        this.io.err(`flowyard: ${e.message}\n`);
        return e.exitCode;
      }
      if (e instanceof Error && (e as NodeJS.ErrnoException).code === 'ENOENT') {
        this.io.err(`flowyard: ${e.message}\n`);
        return 2;
      }
      throw e;
    }
  }

  private async compileCommand(args: Args, json: boolean): Promise<number> {
    const loaded = await this.compile(args);
    const text = writeJson(loaded.value, args.options.has('--compact') ? 0 : 2);
    const out = str(args, '-o');
    if (out !== undefined) {
      await writeFile(out, args.options.has('--compact') ? `${text}\n` : text, 'utf8');
      if (json) {
        this.io.out(`${JSON.stringify({ ok: true, file: out })}\n`);
      }
    } else {
      this.io.out(args.options.has('--compact') ? `${text}\n` : text);
    }
    return 0;
  }

  private async send(args: Args, json: boolean): Promise<number> {
    const loaded = await this.compile(args);
    const conn = this.connect(args);
    const dry = args.command === 'validate' || args.options.has('--dry-run');
    const reply = await request(conn, 'POST', dry ? '/workflows?dryRun=true' : '/workflows',
      writeJson(loaded.value, 0), this.version);
    if (reply.status === 400) {
      this.report(args.target, apiProblems(reply.body, loaded), json);
      return 1;
    }
    if (reply.status < 200 || reply.status >= 300) {
      const failure = statusFailure(reply.status, reply.body);
      this.io.err(`flowyard: ${failure.message}\n`);
      return failure.code;
    }
    const body = responseJson(reply.body);
    if (body === undefined) {
      this.io.err(`flowyard: the server answered ${String(reply.status)} without a JSON body; is FLOWYARD_URL the API?\n`);
      return 3;
    }
    const fields = isObject(body) ? body : new Map<string, JsonValue>();
    const version = fields.get('version');
    const name = textOf(fields.get('name'), '');
    const versionText = isNumber(version) ? version.literal : '?';
    let outcome: string;
    if (dry) {
      outcome = textOf(fields.get('outcome'), '');
    } else {
      outcome = reply.status === 201 ? 'created' : 'unchanged';
    }
    if (json) {
      this.io.out(`${JSON.stringify({ ok: true, name, outcome, version: Number(versionText) })}\n`);
    } else if (dry) {
      const said = outcome === 'unchanged' ? `unchanged (version ${versionText})`
        : outcome === 'new-workflow' ? 'a new workflow (version 1)' : `a new version (${versionText})`;
      this.io.out(`${args.target}: valid; registering ${name} would give ${said}\n`);
    } else {
      this.io.out(`${name}: ${outcome === 'created' ? 'created' : 'unchanged'} version ${versionText}\n`);
    }
    return 0;
  }

  private async exportCommand(args: Args, json: boolean): Promise<number> {
    const format = str(args, '--format') ?? 'yaml';
    if (format !== 'yaml' && format !== 'json') {
      throw new UsageError('--format is yaml or json');
    }
    const version = str(args, '--version');
    if (version !== undefined && !/^[1-9][0-9]*$/.test(version)) {
      throw new UsageError('--version needs a positive integer');
    }
    const conn = this.connect(args);
    const name = encodeURIComponent(args.target);
    const reply = await request(conn, 'GET', version === undefined ? `/workflows/${name}`
      : `/workflows/${name}/versions/${version}`, undefined, this.version);
    if (reply.status !== 200) {
      const failure = statusFailure(reply.status, reply.body);
      this.io.err(`flowyard: ${failure.message}\n`);
      return failure.code;
    }
    const body = responseJson(reply.body);
    if (body === undefined) {
      this.io.err('flowyard: the server answered without a JSON body; is FLOWYARD_URL the API?\n');
      return 3;
    }
    const stored = isObject(body) ? (version === undefined ? body.get('latest') : body) : undefined;
    const definition = isObject(stored) ? stored.get('definition') : undefined;
    const storedVersion = isObject(stored) ? stored.get('version') : undefined;
    if (definition === undefined) {
      this.io.err('flowyard: the response holds no definition\n');
      return 3;
    }
    const v = isNumber(storedVersion) ? storedVersion.literal : '?';
    const text = format === 'json' ? writeJson(definition)
      : emitYaml(definition, [`${args.target} version ${v}, stored form (defaults filled in)`]);
    if (json) {
      this.io.out(`${JSON.stringify({ ok: true, name: args.target, version: Number(v), text })}\n`);
    } else {
      this.io.out(text);
    }
    return 0;
  }
}

/** Runs the CLI; returns the exit code. */
export async function run(argv: readonly string[], io: Io, version: string): Promise<number> {
  return new Cli(io, version).run(argv);
}
