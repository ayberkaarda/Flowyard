import { mkdtempSync, writeFileSync } from 'node:fs';
import { type IncomingMessage, type ServerResponse, createServer } from 'node:http';
import type { AddressInfo } from 'node:net';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { connection, isLoopback } from '../src/cli/http.ts';
import { run } from '../src/cli/run.ts';

interface Seen {
  method: string;
  url: string;
  authorization: string | undefined;
  body: string;
}

const seen: Seen[] = [];
let reply: (req: IncomingMessage, res: ServerResponse) => void = (_req, res) => {
  res.writeHead(500).end();
};
const server = createServer((req, res) => {
  let body = '';
  req.on('data', (c: Buffer) => { body += c.toString(); });
  req.on('end', () => {
    seen.push({ method: req.method ?? '', url: req.url ?? '', authorization: req.headers.authorization, body });
    reply(req, res);
  });
});
let base = '';

beforeAll(async () => {
  await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve));
  base = `http://127.0.0.1:${String((server.address() as AddressInfo).port)}`;
});
afterAll(() => {
  server.close();
});

const dir = mkdtempSync(join(tmpdir(), 'flowyard-cli-'));
const yaml = join(dir, 'w.yaml');
writeFileSync(yaml, 'name: w\ntasks:\n  - key: a\n    handler: echo\n  - key: b\n    handler: teleport\n');

async function cli(argv: string[], env: Record<string, string> = {}): Promise<{ code: number; out: string;
  err: string }> {
  let out = '';
  let err = '';
  const code = await run(argv, { out: (t) => { out += t; }, err: (t) => { err += t; },
    env: { FLOWYARD_URL: base, FLOWYARD_TOKEN: 'secret-token', ...env } }, '0.0.0-test');
  return { code, out, err };
}

function json(status: number, body: unknown): (req: IncomingMessage, res: ServerResponse) => void {
  return (_req, res) => {
    res.writeHead(status, { 'Content-Type': 'application/json' }).end(JSON.stringify(body));
  };
}

describe('CLI (test 17)', () => {
  it('refuses usage errors with exit code 2, --token included', async () => {
    expect((await cli([])).code).toBe(2);
    expect((await cli(['frobnicate', 'x'])).code).toBe(2);
    expect((await cli(['compile'])).code).toBe(2);
    const token = await cli(['register', yaml, '--token', 'x']);
    expect(token.code).toBe(2);
    expect(token.err).toContain('no --token option');
    expect((await cli(['compile', join(dir, 'w.txt')])).code).toBe(2);
  });

  it('compiles without a server', async () => {
    const r = await cli(['compile', '--compact', yaml]);
    expect(r.code).toBe(0);
    expect(r.out).toBe('{"name":"w","tasks":[{"key":"a","handler":"echo"},{"key":"b","handler":"teleport"}]}\n');
  });

  it('maps API violations to source lines (exit 1)', async () => {
    reply = json(400, { violations: [{ code: 'UNKNOWN_HANDLER', path: 'tasks[1].handler', message: 'unknown handler' }] });
    const r = await cli(['validate', yaml]);
    expect(r.code).toBe(1);
    expect(r.err).toContain(`${yaml}:6:5 UNKNOWN_HANDLER tasks[1].handler: unknown handler`);
    expect(seen.at(-1)).toMatchObject({ method: 'POST', url: '/workflows?dryRun=true',
      authorization: 'Bearer secret-token' });
  });

  it('maps a malformed-body detail through its leading path', async () => {
    reply = json(400, { detail: 'tasks[0].key: duplicate field' });
    const r = await cli(['register', yaml]);
    expect(r.code).toBe(1);
    expect(r.err).toContain(':3:5 MALFORMED_BODY tasks[0].key: duplicate field');
  });

  it('reports created, unchanged and dry-run outcomes', async () => {
    reply = json(201, { name: 'w', version: 3 });
    expect((await cli(['register', yaml])).out).toBe('w: created version 3\n');
    reply = json(200, { name: 'w', version: 3 });
    expect((await cli(['register', yaml])).out).toBe('w: unchanged version 3\n');
    reply = json(200, { name: 'w', outcome: 'new-version', version: 4 });
    const dry = await cli(['register', '--dry-run', '--json', yaml]);
    expect(JSON.parse(dry.out)).toEqual({ ok: true, name: 'w', outcome: 'new-version', version: 4 });
  });

  it('uses exit code 4 for 409 and 413, 3 for 401 and 5xx', async () => {
    reply = json(409, { detail: 'retry' });
    expect((await cli(['register', yaml])).code).toBe(4);
    reply = json(413, { detail: 'too large' });
    expect((await cli(['register', yaml])).code).toBe(4);
    reply = json(401, { detail: 'no' });
    expect((await cli(['register', yaml])).code).toBe(3);
    reply = json(503, { detail: 'down' });
    expect((await cli(['register', yaml])).code).toBe(3);
  });

  it('does not follow redirects and never prints the token', async () => {
    reply = (_req, res) => { res.writeHead(307, { Location: 'http://127.0.0.1:1/elsewhere' }).end(); };
    const r = await cli(['register', yaml]);
    expect(r.code).toBe(3);
    expect(r.out + r.err).not.toContain('secret-token');
  });

  it('sends no Authorization header without a token', async () => {
    reply = json(201, { name: 'w', version: 1 });
    await cli(['register', yaml], { FLOWYARD_TOKEN: '' });
    expect(seen.at(-1)?.authorization).toBeUndefined();
  });

  it('exports a stored version as YAML', async () => {
    reply = json(200, { name: 'w', latest: { version: 2, definition: { name: 'w', tasks: [{ key: 'a',
      handler: 'echo', maxAttempts: 3 }] } } });
    const r = await cli(['export', 'w']);
    expect(r.code).toBe(0);
    expect(r.out).toBe('# w version 2, stored form (defaults filled in)\nname: w\ntasks:\n  - key: a\n    handler: echo\n'
      + '    maxAttempts: 3\n');
    expect(seen.at(-1)?.url).toBe('/workflows/w');
  });

  it('fails a .ts source clearly on a Node without type stripping', async () => {
    const ts = join(dir, 'w.ts');
    writeFileSync(ts, 'export default 1;\n');
    process.env.FLOWYARD_TEST_NO_TYPE_STRIPPING = '1';
    try {
      const r = await cli(['compile', ts]);
      expect(r.code).toBe(2);
      expect(r.err).toContain('Node 22.18 or later');
    } finally {
      delete process.env.FLOWYARD_TEST_NO_TYPE_STRIPPING;
    }
  });
});

describe('CLI, review findings', () => {
  it('never prints a token that is not a valid header value (finding 3)', async () => {
    const file = join(dir, 'two-line-token');
    writeFileSync(file, 'SECRET456\nline2\n');
    const fromFile = await cli(['register', yaml, '--token-file', file]);
    expect(fromFile.code).toBe(2);
    expect(fromFile.out + fromFile.err).not.toContain('SECRET456');
    const fromEnv = await cli(['register', yaml], { FLOWYARD_TOKEN: 'SECRET789\r\rx' });
    expect(fromEnv.code).toBe(2);
    expect(fromEnv.out + fromEnv.err).not.toContain('SECRET789');
  });

  it('does not echo --token=<value> (finding 4)', async () => {
    const r = await cli(['register', yaml, '--token=SECRET123']);
    expect(r.code).toBe(2);
    expect(r.out + r.err).not.toContain('SECRET123');
  });

  it('exits 3 for a 2xx answer that is not JSON', async () => {
    reply = (_req, res) => { res.writeHead(200, { 'Content-Type': 'text/html' }).end('<html>proxy</html>'); };
    const r = await cli(['register', yaml]);
    expect(r.code).toBe(3);
    expect(r.err).toContain('without a JSON body');
  });

  it('keeps the base path of FLOWYARD_URL', async () => {
    reply = json(201, { name: 'w', version: 1 });
    await cli(['register', yaml], { FLOWYARD_URL: `${base}/flowyard/` });
    expect(seen.at(-1)?.url).toBe('/flowyard/workflows');
  });

  it('names only the origin and a system code when the server cannot be reached', async () => {
    const r = await cli(['register', yaml], { FLOWYARD_URL: 'http://127.0.0.1:1' });
    expect(r.code).toBe(3);
    expect(r.err).toMatch(/^flowyard: cannot reach http:\/\/127\.0\.0\.1:1( \([A-Z]+\))?\n$/);
  });
});

describe('token rules', () => {
  const warn = (): void => undefined;

  it('trims one trailing line break of the token file', () => {
    const file = join(dir, 'token');
    writeFileSync(file, 'abc\n');
    expect(connection({ FLOWYARD_URL: 'https://x.example' }, file, warn).token).toBe('abc');
  });

  it('decides loopback from the URL alone', () => {
    for (const u of ['http://localhost:8080', 'http://127.0.0.2', 'http://[::1]:8080']) {
      expect(isLoopback(new URL(u)), u).toBe(true);
    }
    for (const u of ['http://localhost.example', 'http://10.0.0.1', 'http://loopback-alias.test']) {
      expect(isLoopback(new URL(u)), u).toBe(false);
    }
  });

  it('refuses plain http to other hosts unless allowed', () => {
    expect(() => connection({ FLOWYARD_URL: 'http://10.0.0.1:8080', FLOWYARD_TOKEN: 't' }, undefined, warn))
      .toThrow(/refusing to send the token/);
    expect(connection({ FLOWYARD_URL: 'http://10.0.0.1:8080', FLOWYARD_TOKEN: 't', FLOWYARD_ALLOW_HTTP: '1' },
      undefined, warn).token).toBe('t');
    expect(connection({ FLOWYARD_URL: 'http://10.0.0.1:8080' }, undefined, warn).token).toBeUndefined();
  });
});
