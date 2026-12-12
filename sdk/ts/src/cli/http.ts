import { readFileSync, statSync } from 'node:fs';
import { isIP } from 'node:net';

/** Connection settings of the CLI. */
export interface Connection {
  readonly url: URL;
  readonly token?: string;
}

/** A refused or failed connection setting (exit code 3) or a usage error (exit code 2). */
export class ConnectionError extends Error {
  readonly exitCode: number;

  constructor(message: string, exitCode: number) {
    super(message);
    this.name = 'ConnectionError';
    this.exitCode = exitCode;
  }
}

/** Loopback by the URL alone, without a DNS lookup: `localhost`, `127.0.0.0/8`, `::1`. */
export function isLoopback(url: URL): boolean {
  const host = url.hostname.replace(/^\[|\]$/g, '').toLowerCase();
  if (host === 'localhost') {
    return true;
  }
  if (isIP(host) === 4) {
    return host.startsWith('127.');
  }
  if (isIP(host) === 6) {
    return host === '::1' || host === '0:0:0:0:0:0:0:1';
  }
  return false;
}

/**
 * The connection from the environment and `--token-file`: `FLOWYARD_URL` (default `http://localhost:8080`), the
 * token from `FLOWYARD_TOKEN` or the file (one trailing line break trimmed). The token is only sent over https or to
 * a loopback host unless `FLOWYARD_ALLOW_HTTP=1`.
 */
export function connection(env: NodeJS.ProcessEnv, tokenFile: string | undefined, warn: (line: string) => void):
  Connection {
  let url: URL;
  try {
    url = new URL(env.FLOWYARD_URL ?? 'http://localhost:8080');
  } catch {
    throw new ConnectionError(`FLOWYARD_URL is not a URL: ${env.FLOWYARD_URL ?? ''}`, 2);
  }
  if (url.protocol !== 'http:' && url.protocol !== 'https:') {
    throw new ConnectionError('FLOWYARD_URL must be an http or https URL', 2);
  }
  let token = env.FLOWYARD_TOKEN === '' ? undefined : env.FLOWYARD_TOKEN;
  if (tokenFile !== undefined) {
    try {
      token = readFileSync(tokenFile, 'utf8').replace(/\r?\n$/, '');
    } catch {
      throw new ConnectionError(`cannot read the token file ${tokenFile}`, 2);
    }
    if (process.platform !== 'win32') {
      try {
        if ((statSync(tokenFile).mode & 0o077) !== 0) {
          warn(`warning: the token file ${tokenFile} is readable by other users; chmod 600 it`);
        }
      } catch {
        // the read above succeeded; a failed stat only skips the warning
      }
    }
  }
  if (token !== undefined && url.protocol === 'http:' && !isLoopback(url) && env.FLOWYARD_ALLOW_HTTP !== '1') {
    throw new ConnectionError(`refusing to send the token over plain http to ${url.host}; use https, or set `
      + 'FLOWYARD_ALLOW_HTTP=1 if the network is trusted', 3);
  }
  return token === undefined ? { url } : { url, token };
}

/** The response of one request: status and body text. */
export interface Reply {
  readonly status: number;
  readonly body: string;
}

/** One request; redirects are refused so the token cannot be carried elsewhere. */
export async function request(conn: Connection, method: 'GET' | 'POST', path: string, body: string | undefined,
  version: string): Promise<Reply> {
  const headers: Record<string, string> = { 'User-Agent': `flowyard-cli/${version}`, Accept: 'application/json' };
  if (conn.token !== undefined) {
    headers.Authorization = `Bearer ${conn.token}`;
  }
  if (body !== undefined) {
    headers['Content-Type'] = 'application/json';
  }
  const target = new URL(path, conn.url);
  let response: Response;
  try {
    response = await fetch(target, { method, headers, redirect: 'error', ...(body === undefined ? {} : { body }) });
  } catch (e) {
    const cause = e instanceof Error && e.cause instanceof Error ? e.cause.message : e instanceof Error ? e.message
      : String(e);
    throw new ConnectionError(`cannot reach ${target.origin}: ${cause}`, 3);
  }
  return { status: response.status, body: await response.text() };
}
