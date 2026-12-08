import { useQueryClient } from '@tanstack/react-query';
import { useEffect, type ReactNode } from 'react';
import { Navigate, useLocation } from 'react-router';
import { useToast } from '../components/toastContext';
import { useAuthToken } from './useAuth';

/**
 * Renders the app only with a stored token. Without one (never signed in, signed out, or a 401
 * dropped it) it goes to sign-in and remembers where the operator was headed.
 */
export function RequireAuth({ children }: { children: ReactNode }) {
  const token = useAuthToken();
  const location = useLocation();
  const client = useQueryClient();
  const { clear: clearToasts } = useToast();

  useEffect(() => {
    // Signed out: nothing fetched under the old token stays in memory or on screen.
    if (token) return;
    client.clear();
    clearToasts();
  }, [token, client, clearToasts]);

  if (!token) {
    const next = `${location.pathname}${location.search}`;
    const query = next === '/' ? '' : `?next=${encodeURIComponent(next)}`;
    return <Navigate to={`/sign-in${query}`} replace />;
  }
  return children;
}
