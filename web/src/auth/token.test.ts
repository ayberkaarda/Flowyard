import { afterEach, describe, expect, it, vi } from 'vitest';
import { clearToken, devTokenPrefill, readToken, rejectToken, safeNext, signedOutReason, storeToken, subscribeAuth, TOKEN_STORAGE_KEY } from './token';

afterEach(() => {
  sessionStorage.clear();
  localStorage.clear();
  vi.unstubAllEnvs();
});

describe('operator token storage', () => {
  it('keeps the token in sessionStorage only, trimmed', () => {
    storeToken('  abc-token-0123456789-abcdef \n');
    expect(readToken()).toBe('abc-token-0123456789-abcdef');
    expect(sessionStorage.getItem(TOKEN_STORAGE_KEY)).toBe('abc-token-0123456789-abcdef');
    expect(localStorage.length).toBe(0);
    expect(document.cookie).toBe('');
  });

  it('clears it on sign-out and remembers why', () => {
    storeToken('abc-token-0123456789-abcdef');
    clearToken('signed-out');
    expect(readToken()).toBeNull();
    expect(sessionStorage.getItem(TOKEN_STORAGE_KEY)).toBeNull();
    expect(signedOutReason()).toBe('signed-out');
  });

  it('tells subscribers when the API rejects the token', () => {
    storeToken('abc-token-0123456789-abcdef');
    const listener = vi.fn();
    const unsubscribe = subscribeAuth(listener);
    rejectToken();
    expect(listener).toHaveBeenCalledTimes(1);
    expect(readToken()).toBeNull();
    expect(signedOutReason()).toBe('rejected');
    // Further 401s from requests still in flight change nothing.
    rejectToken();
    expect(listener).toHaveBeenCalledTimes(1);
    unsubscribe();
  });

  it('follows only same-app paths after sign-in', () => {
    expect(safeNext('/runs/abc?task=x')).toBe('/runs/abc?task=x');
    expect(safeNext(null)).toBe('/runs');
    expect(safeNext('https://evil.example')).toBe('/runs');
    expect(safeNext('//evil.example')).toBe('/runs');
    expect(safeNext('/\\evil.example')).toBe('/runs');
    expect(safeNext('/sign-in?next=/runs')).toBe('/runs');
  });

  it('prefills from VITE_FLOWYARD_DEV_TOKEN in development only', () => {
    vi.stubEnv('VITE_FLOWYARD_DEV_TOKEN', 'dev-token-0123456789-abcdef');
    vi.stubEnv('DEV', true);
    expect(devTokenPrefill()).toBe('dev-token-0123456789-abcdef');
    vi.stubEnv('DEV', false);
    expect(devTokenPrefill()).toBe('');
  });
});
