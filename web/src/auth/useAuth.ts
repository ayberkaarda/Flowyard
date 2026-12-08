import { useSyncExternalStore } from 'react';
import { readToken, signedOutReason, subscribeAuth, type SignedOutReason } from './token';

export function useAuthToken(): string | null {
  return useSyncExternalStore(subscribeAuth, readToken, () => null);
}

export function useSignedOutReason(): SignedOutReason {
  return useSyncExternalStore(subscribeAuth, signedOutReason, () => 'none');
}
