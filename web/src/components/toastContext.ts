import { createContext, useContext } from 'react';

export interface ToastInput {
  tone: 'success' | 'error';
  message: string;
  /** A link to a page, or a button that runs `run` (a retry, for example). */
  action?: { label: string; to: string } | { label: string; run: () => void };
  /** Errors stay until cleared by default; successes leave after 6 s. */
  sticky?: boolean;
  /** Toasts sharing a key replace each other and can be cleared together. */
  key?: string;
}

export interface ToastApi {
  show: (toast: ToastInput) => void;
  clear: (key?: string) => void;
}

export const ToastContext = createContext<ToastApi>({ show: () => undefined, clear: () => undefined });

export function useToast(): ToastApi {
  return useContext(ToastContext);
}
