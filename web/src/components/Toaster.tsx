import { useCallback, useEffect, useMemo, useState, type ReactNode } from 'react';
import { Link } from 'react-router';
import { StateDot } from './ui';
import { Icon } from './icons';
import { ToastContext, type ToastApi, type ToastInput } from './toastContext';

export const TOAST_MS = 6000;

/** Bottom right, one at a time. Successes leave after 6 s; errors stay until the problem clears. */
export function Toaster({ children }: { children: ReactNode }) {
  const [toast, setToast] = useState<(ToastInput & { id: number }) | null>(null);

  const show = useCallback((input: ToastInput) => {
    setToast({ ...input, id: Date.now() + Math.random() });
  }, []);
  const clear = useCallback((key?: string) => {
    setToast((current) => (key === undefined || current?.key === key ? null : current));
  }, []);

  useEffect(() => {
    if (!toast) return undefined;
    const sticky = toast.sticky ?? toast.tone === 'error';
    if (sticky) return undefined;
    const timer = setTimeout(() => {
      setToast((current) => (current?.id === toast.id ? null : current));
    }, TOAST_MS);
    return () => {
      clearTimeout(timer);
    };
  }, [toast]);

  const api = useMemo<ToastApi>(() => ({ show, clear }), [show, clear]);
  const action = toast?.action;

  return (
    <ToastContext.Provider value={api}>
      {children}
      <div className="toast-region" aria-live="polite">
        {toast && (
          <div key={toast.id} className="toast" role={toast.tone === 'error' ? 'alert' : 'status'}>
            <StateDot state={toast.tone === 'error' ? 'dead' : 'succeeded'} size={26} ring={0} glyph={14} />
            <span className="toast__msg">{toast.message}</span>
            {action &&
              ('to' in action ? (
                <Link to={action.to} className="toast__action" onClick={() => { clear(); }}>
                  {action.label}
                </Link>
              ) : (
                <button
                  type="button"
                  className="toast__action toast__action--button"
                  onClick={() => {
                    clear();
                    action.run();
                  }}
                >
                  {action.label}
                </button>
              ))}
            {(toast.sticky ?? toast.tone === 'error') && (
              <button type="button" className="toast__close" aria-label="Dismiss" onClick={() => { clear(); }}>
                <Icon name="close" size={14} />
              </button>
            )}
          </div>
        )}
      </div>
    </ToastContext.Provider>
  );
}
