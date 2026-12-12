import { readToken, rejectToken } from '../auth/token';
import type { Problem, Violation } from './types';
import { arr, obj } from './normalize';

export const API_BASE = '/api';

/** A non-2xx answer. `problem` carries the RFC 7807 body when the API sent one. */
export class ApiError extends Error {
  readonly status: number;
  readonly problem: Problem | null;
  readonly contentType: string;
  /** Seconds from a Retry-After header (429 and 503 answers), when the API sent one. */
  readonly retryAfter: number | null;

  constructor(status: number, problem: Problem | null, contentType: string, retryAfter: number | null = null) {
    super(problem?.detail ?? problem?.title ?? `Request failed with status ${status}`);
    this.name = 'ApiError';
    this.status = status;
    this.problem = problem;
    this.contentType = contentType;
    this.retryAfter = retryAfter;
  }
}

/** The network itself failed: the API could not be reached at all. */
export class NetworkError extends Error {
  constructor(cause: unknown) {
    super("Couldn't reach the API.", { cause });
    this.name = 'NetworkError';
  }
}

function toProblem(body: unknown): Problem | null {
  const o = obj(body);
  if (Object.keys(o).length === 0) return null;
  const violations: Violation[] = arr(o.violations).map((v) => {
    const vo = obj(v);
    return {
      code: typeof vo.code === 'string' ? vo.code : 'INVALID',
      path: typeof vo.path === 'string' ? vo.path : '',
      message: typeof vo.message === 'string' ? vo.message : '',
    };
  });
  return {
    type: typeof o.type === 'string' ? o.type : undefined,
    title: typeof o.title === 'string' ? o.title : undefined,
    status: typeof o.status === 'number' ? o.status : undefined,
    detail: typeof o.detail === 'string' ? o.detail : undefined,
    violations,
  };
}

/** Retry-After in seconds; the HTTP-date form is turned into seconds from now. */
export function retryAfterSeconds(header: string | null, now = Date.now()): number | null {
  if (!header) return null;
  const trimmed = header.trim();
  if (/^\d+$/.test(trimmed)) return Number(trimmed);
  const at = Date.parse(trimmed);
  return Number.isNaN(at) ? null : Math.max(0, Math.ceil((at - now) / 1000));
}

interface RequestOptions {
  /** Sign-in checks a token before storing it: a 401 then belongs to the form, not the session. */
  token?: string;
  /** Hand back the body's text untouched (numbers keep their exact literals). */
  raw?: boolean;
}

async function request(path: string, init: RequestInit, options: RequestOptions = {}): Promise<unknown> {
  let response: Response;
  const token = options.token ?? readToken();
  const headers = new Headers(init.headers);
  headers.set('Accept', 'application/json, application/problem+json');
  if (token) headers.set('Authorization', `Bearer ${token}`);
  try {
    response = await fetch(`${API_BASE}${path}`, { ...init, headers });
  } catch (error) {
    if (init.signal?.aborted) throw error;
    throw new NetworkError(error);
  }
  const contentType = response.headers.get('Content-Type') ?? '';
  const text = await response.text();
  let body: unknown = null;
  if (text) {
    try {
      body = JSON.parse(text) as unknown;
    } catch {
      body = null;
    }
  }
  if (!response.ok) {
    // The token is missing, wrong or was rotated: drop it, and the app returns to sign-in.
    if (response.status === 401 && options.token === undefined) rejectToken();
    // A proxy answering for a missing backend has no JSON body: treat it as unreachable.
    if ((response.status === 502 || response.status === 503 || response.status === 504) && body === null) {
      throw new NetworkError(new Error(`status ${response.status}`));
    }
    throw new ApiError(response.status, toProblem(body), contentType.split(';')[0] ?? '', retryAfterSeconds(response.headers.get('Retry-After')));
  }
  return options.raw ? text : body;
}

export function apiGet(path: string, signal?: AbortSignal): Promise<unknown> {
  return request(path, { method: 'GET', signal });
}

export function apiPost(path: string, body?: unknown, extraHeaders?: Record<string, string>): Promise<unknown> {
  return request(path, {
    method: 'POST',
    headers: { ...(body === undefined ? {} : { 'Content-Type': 'application/json' }), ...extraHeaders },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
}

export function apiPut(path: string, body: unknown): Promise<unknown> {
  return request(path, { method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) });
}

export function apiDelete(path: string): Promise<unknown> {
  return request(path, { method: 'DELETE' });
}

/** Sends text that is already JSON (the register form posts what the user typed). */
export function apiPostRaw(path: string, json: string, extraHeaders?: Record<string, string>): Promise<unknown> {
  return request(path, { method: 'POST', headers: { 'Content-Type': 'application/json', ...extraHeaders }, body: json });
}

/** POSTs text that is already JSON and hands back the answer's text untouched (exact numbers). */
export async function apiPostRawText(path: string, json: string): Promise<string> {
  const text = await request(path, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: json }, { raw: true });
  return typeof text === 'string' ? text : '';
}

/** GET returning the response text as sent, for values that must not pass through JS numbers. */
export async function apiGetText(path: string, signal?: AbortSignal): Promise<string> {
  const text = await request(path, { method: 'GET', signal }, { raw: true });
  return typeof text === 'string' ? text : '';
}

/** Asks the API whether `token` is accepted, without storing it or touching the session. */
export async function verifyToken(token: string): Promise<void> {
  await request('/runs?page=0&size=1', { method: 'GET' }, { token });
}
