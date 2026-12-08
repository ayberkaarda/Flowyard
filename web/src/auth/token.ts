/**
 * The operator token. It lives in sessionStorage only: it is gone when the tab closes and is
 * never written to localStorage, a cookie or a URL. Components follow it through
 * `subscribeAuth`, so a 401 anywhere sends the whole app back to sign-in.
 */
export const TOKEN_STORAGE_KEY = 'flowyard.token';

/** Why the app is signed out: never signed in, signed out by hand, or the API refused the token. */
export type SignedOutReason = 'none' | 'signed-out' | 'rejected';

let reason: SignedOutReason = 'none';
let memoryToken: string | null = null;
const listeners = new Set<() => void>();

function notify() {
  for (const listener of listeners) listener();
}

export function readToken(): string | null {
  try {
    const stored = sessionStorage.getItem(TOKEN_STORAGE_KEY);
    return stored && stored.length > 0 ? stored : null;
  } catch {
    // Storage can be blocked; the token then lasts for this page only.
    return memoryToken;
  }
}

export function storeToken(token: string): void {
  const value = token.trim();
  memoryToken = value;
  try {
    sessionStorage.setItem(TOKEN_STORAGE_KEY, value);
  } catch {
    // See readToken.
  }
  reason = 'none';
  notify();
}

export function clearToken(why: Exclude<SignedOutReason, 'none'> = 'signed-out'): void {
  memoryToken = null;
  try {
    sessionStorage.removeItem(TOKEN_STORAGE_KEY);
  } catch {
    // See readToken.
  }
  reason = why;
  notify();
}

/** Called by the API client on any 401: the stored token is no longer accepted. */
export function rejectToken(): void {
  if (readToken() === null && reason === 'rejected') return;
  clearToken('rejected');
}

export function signedOutReason(): SignedOutReason {
  return reason;
}

export function subscribeAuth(listener: () => void): () => void {
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
  };
}

/** The dev-only prefill for the sign-in field. Production builds never read it. */
export function devTokenPrefill(): string {
  if (!import.meta.env.DEV) return '';
  const value: unknown = import.meta.env.VITE_FLOWYARD_DEV_TOKEN;
  return typeof value === 'string' ? value : '';
}

/** Only same-app paths are followed after sign-in, never another origin. */
export function safeNext(next: string | null | undefined): string {
  if (!next?.startsWith('/') || next.startsWith('//') || next.startsWith('/\\') || next.startsWith('/sign-in')) return '/runs';
  return next;
}
