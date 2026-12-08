import { useEffect, useId, useRef, useState, type KeyboardEvent } from 'react';
import { ApiError } from '../../api/client';
import { describeError } from '../../api/errors';
import { useCancelRun } from '../../api/queries';
import type { RunDetail } from '../../api/types';
import { useToast } from '../../components/toastContext';
import { StateDot } from '../../components/ui';
import { isTerminalRunState } from '../../domain/taskState';

function plural(n: number, one: string, many: string): string {
  return `${n} ${n === 1 ? one : many}`;
}

/** What a cancel does to this run's tasks, in the order an operator weighs it. */
function consequences(run: RunDetail) {
  const waiting = run.tasks.filter((t) => t.state === 'PENDING' || t.state === 'READY').length;
  const running = run.tasks.filter((t) => t.state === 'RUNNING');
  const finished = run.tasks.filter((t) => t.state === 'SUCCEEDED').length;
  return { waiting, running, finished };
}

interface DialogProps {
  run: RunDetail;
  pending: boolean;
  error: string | null;
  onConfirm: (stopping: number) => void;
  onClose: () => void;
}

function CancelDialog({ run, pending, error, onConfirm, onClose }: DialogProps) {
  const dialogRef = useRef<HTMLDivElement>(null);
  const keepRef = useRef<HTMLButtonElement>(null);
  const titleId = useId();
  const descId = useId();
  // Frozen when the dialog opens: live events may cancel the tasks before the answer arrives.
  const [{ waiting, running, finished }] = useState(() => consequences(run));

  useEffect(() => {
    // The safe choice has focus, so Enter never cancels a run by accident.
    keepRef.current?.focus();
  }, []);

  const onKeyDown = (e: KeyboardEvent<HTMLDivElement>) => {
    if (e.key === 'Escape') {
      // Stops here, so the page does not also close the task inspector.
      e.stopPropagation();
      if (!pending) onClose();
      return;
    }
    if (e.key !== 'Tab') return;
    const focusable = [...(dialogRef.current?.querySelectorAll<HTMLElement>('button:not([disabled])') ?? [])];
    const first = focusable[0];
    const last = focusable[focusable.length - 1];
    if (!first || !last) return;
    if (e.shiftKey && document.activeElement === first) {
      e.preventDefault();
      last.focus();
    } else if (!e.shiftKey && document.activeElement === last) {
      e.preventDefault();
      first.focus();
    }
  };

  return (
    <div
      className="modal-backdrop"
      onMouseDown={(e) => {
        if (e.target === e.currentTarget && !pending) onClose();
      }}
    >
      <div
        ref={dialogRef}
        className="modal"
        role="alertdialog"
        aria-modal="true"
        aria-labelledby={titleId}
        aria-describedby={descId}
        onKeyDown={onKeyDown}
      >
        <h2 id={titleId} className="disp modal__title">
          Cancel this run?
        </h2>
        <div id={descId} className="modal__body">
          <ul className="consequences">
            {waiting > 0 && (
              <li>
                <StateDot state="pending" size={22} ring={2} glyph={11} />
                <span>
                  <b>{plural(waiting, 'waiting task', 'waiting tasks')}</b> won't start; they move to Cancelled.
                </span>
              </li>
            )}
            {running.length > 0 && (
              <li>
                <StateDot state="running" size={22} ring={2} glyph={11} />
                <span>
                  <b>{plural(running.length, 'running task', 'running tasks')}</b>
                  {running.length <= 3 && <> ({running.map((t) => t.key).join(', ')})</>}
                  {running.length === 1
                    ? ' loses its lease and its worker drops it.'
                    : ' lose their leases and their workers drop them.'}{' '}
                  A handler already midway may still finish its side effect.
                </span>
              </li>
            )}
            {finished > 0 && (
              <li>
                <StateDot state="succeeded" size={22} ring={2} glyph={11} />
                <span>
                  <b>{plural(finished, 'finished task', 'finished tasks')}</b> keep{finished === 1 ? 's its' : ' their'} output.
                </span>
              </li>
            )}
          </ul>
          <p>The run ends as Cancelled and can't be resumed.</p>
        </div>
        {error && (
          <div className="banner banner--error" role="alert">
            {error}
          </div>
        )}
        <div className="actions actions--end">
          <button ref={keepRef} type="button" className="btn ghost" onClick={onClose} disabled={pending}>
            Keep it running
          </button>
          <button
            type="button"
            className="btn destructive"
            onClick={() => {
              onConfirm(waiting + running.length);
            }}
            disabled={pending}
          >
            {pending ? 'Cancelling…' : 'Cancel run'}
          </button>
        </div>
      </div>
    </div>
  );
}

/**
 * The run header's "Cancel run" action and its confirmation. Finished runs show it disabled.
 * The request lives here, not in the dialog: the live stream often reports the run cancelled
 * before the HTTP answer arrives, and the outcome must still be confirmed with a toast.
 */
export function CancelRunButton({ run }: { run: RunDetail }) {
  const [open, setOpen] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const triggerRef = useRef<HTMLButtonElement>(null);
  const cancel = useCancelRun();
  const toast = useToast();
  const terminal = isTerminalRunState(run.state);

  const close = () => {
    setOpen(false);
    setError(null);
    requestAnimationFrame(() => triggerRef.current?.focus());
  };

  const confirm = (stopping: number) => {
    setError(null);
    cancel.mutate(run.id, {
      onSuccess: () => {
        toast.show({
          tone: 'success',
          message: stopping > 0 ? `Run cancelled. ${plural(stopping, 'task', 'tasks')} won't run.` : 'Run cancelled.',
        });
        close();
      },
      onError: (err) => {
        if (err instanceof ApiError && err.status === 409) {
          toast.show({ tone: 'error', message: 'This run had already finished, so there was nothing to cancel.', sticky: false });
          close();
          return;
        }
        setError(describeError(err));
      },
    });
  };

  return (
    <>
      <button
        ref={triggerRef}
        type="button"
        className="btn danger"
        disabled={terminal}
        title={terminal ? 'This run has finished.' : undefined}
        aria-haspopup="dialog"
        onClick={() => {
          setOpen(true);
        }}
      >
        Cancel run
      </button>
      {/* A run that finishes on its own closes the dialog: nothing is left to confirm. */}
      {open && (!terminal || cancel.isPending) && (
        <CancelDialog run={run} pending={cancel.isPending} error={error} onConfirm={confirm} onClose={close} />
      )}
    </>
  );
}
