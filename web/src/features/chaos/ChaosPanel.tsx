import { useQueryClient } from '@tanstack/react-query';
import { useMemo, useRef, useState } from 'react';
import {
  chaosKeys,
  STALL_SECONDS,
  useChaosStatus,
  useKillWorker,
  useStallDatabase,
  type ChaosAction,
  type ChaosStatus,
  type KillTarget,
} from '../../api/chaos';
import { ApiError } from '../../api/client';
import type { RunDetail } from '../../api/types';
import { Icon } from '../../components/icons';
import { useToast } from '../../components/toastContext';
import { StateDot } from '../../components/ui';
import { isTerminalRunState } from '../../domain/taskState';
import { ChaosConfirm } from './ChaosConfirm';
import { ChaosTimeline } from './ChaosTimeline';
import { recordInjection, type Journal } from './journal';
import { cachedRuns, updateJournal, useChaosJournal } from './journalStore';
import { chaosBlocked, chaosVisible, defaultWorker, describeChaosError, killGone, killTarget, tasksOnWorker } from './rules';
import { deriveTimeline } from './timeline';

interface Props {
  run: RunDetail;
  selectedKey: string | null;
  now: number;
}

/** The chaos strip under the run graph. Renders nothing unless the API has chaos switched on. */
export function ChaosPanel(props: Props) {
  const status = useChaosStatus({ poll: true });
  if (!chaosVisible(status) || !status.data) return null;
  return <ChaosCard {...props} status={status.data} />;
}

function listTasks(keys: string[]): string {
  if (keys.length <= 3) return keys.join(', ');
  return `${keys.slice(0, 3).join(', ')} and ${keys.length - 3} more`;
}

function ChaosCard({ run, selectedKey, now, status }: Props & { status: ChaosStatus }) {
  const client = useQueryClient();
  const toast = useToast();
  const kill = useKillWorker();
  const stall = useStallDatabase();
  const journal = useChaosJournal();
  const [choice, setChoice] = useState<string | null>(null);
  const [dialog, setDialog] = useState<'kill' | 'stall' | null>(null);
  // The process the operator confirms is the one they saw when the dialog opened.
  const [target, setTarget] = useState<KillTarget | null>(null);
  const [error, setError] = useState<string | null>(null);
  const killRef = useRef<HTMLButtonElement>(null);
  const stallRef = useRef<HTMLButtonElement>(null);

  const workers = status.workers;
  const worker = choice && workers.some((w) => w.workerId === choice) ? choice : defaultWorker(workers, run, selectedKey);

  const terminal = isTerminalRunState(run.state);
  const timeline = useMemo(() => deriveTimeline(journal, run.id, run, now), [journal, run, now]);
  const pending = kill.isPending || stall.isPending;

  const close = (which: 'kill' | 'stall') => {
    setDialog(null);
    setError(null);
    requestAnimationFrame(() => (which === 'kill' ? killRef : stallRef).current?.focus());
  };

  /**
   * Takes the cache snapshot the moment the action is sent (the task a killed worker held must be read as
   * it was), then records the action with the API's own id and timestamp once it is accepted.
   */
  const begin = (kind: 'worker.kill' | 'database.stall', target: string | null, seconds: number | null) => {
    const sentAt = new Date().toISOString();
    const runs = cachedRuns(client);
    return (action: ChaosAction) => {
      updateJournal(client, (j: Journal) =>
        recordInjection(j, {
          kind,
          target: action.target ?? target,
          seconds: action.seconds ?? seconds,
          ts: action.ts ?? sentAt,
          eventId: action.id,
          source: 'local',
          runs,
          runId: run.id,
        }),
      );
    };
  };

  const fail = async (err: unknown, which: 'kill' | 'stall') => {
    let stillOn = false;
    let restarted = false;
    if (err instanceof ApiError && err.status === 404) {
      // Off, gone, or restarted under the same id? Ask again before saying which.
      await client.refetchQueries({ queryKey: chaosKeys.status });
      const fresh = client.getQueryData<ChaosStatus>(chaosKeys.status);
      stillOn = fresh?.enabled === true;
      restarted = which === 'kill' && target !== null && killGone(target, fresh) === 'restarted';
    }
    const { message, disabled } = describeChaosError(err, {
      chaosStillOn: stillOn,
      worker: which === 'kill' ? (target?.workerId ?? worker) : null,
      restarted,
    });
    if (disabled || (err instanceof ApiError && err.status === 404)) {
      toast.show({ tone: 'error', message, sticky: false });
      close(which);
      return;
    }
    setError(message);
  };

  const confirmKill = () => {
    if (!target) return;
    setError(null);
    const record = begin('worker.kill', target.workerId, null);
    kill.mutate(target, {
      onSuccess: (action) => {
        record(action);
        toast.show({ tone: 'success', message: `${target.workerId} was told to halt. The timeline follows the recovery.` });
        close('kill');
      },
      onError: (err) => {
        void fail(err, 'kill');
      },
    });
  };

  const confirmStall = () => {
    setError(null);
    const record = begin('database.stall', 'task_instance', STALL_SECONDS);
    stall.mutate(STALL_SECONDS, {
      onSuccess: (action) => {
        record(action);
        toast.show({ tone: 'success', message: `The task table is locked for ${STALL_SECONDS} s.` });
        close('stall');
      },
      onError: (err) => {
        void fail(err, 'stall');
      },
    });
  };

  const onWorker = tasksOnWorker(run, target?.workerId ?? worker);
  const blocked = chaosBlocked(status, terminal);
  const stalled = status.stallInProgress;

  return (
    <section className="card chaos" aria-label="Chaos">
      <div className="chaos__head">
        <h2 className="disp chaos__title">Chaos</h2>
        <span className="chaos__sub">Break something on purpose, then watch this run recover.</span>
        <span className="grow" />
        <label className="select">
          Worker
          <select
            value={worker ?? ''}
            disabled={workers.length === 0 || blocked !== null}
            onChange={(e) => {
              setChoice(e.target.value);
            }}
          >
            {workers.length === 0 && <option value="">No live workers</option>}
            {workers.map((w) => {
              const keys = tasksOnWorker(run, w.workerId);
              const suffix = keys.length > 0 ? ` · runs ${listTasks(keys)}` : w.busySlots > 0 ? ` · ${w.busySlots} busy` : ' · idle';
              return (
                <option key={w.workerId} value={w.workerId}>
                  {w.workerId}
                  {suffix}
                </option>
              );
            })}
          </select>
        </label>
        <button
          ref={killRef}
          type="button"
          className="btn primary"
          aria-haspopup="dialog"
          disabled={!worker || blocked !== null || pending}
          title={blocked ?? undefined}
          onClick={() => {
            if (!worker) return;
            setTarget(killTarget(workers, worker));
            setDialog('kill');
          }}
        >
          <svg width="16" height="16" viewBox="0 0 16 16" fill="currentColor" aria-hidden="true">
            <path d="M9.5 1 3 9h4.5L6 15l7-8.5H8.5z" />
          </svg>
          Kill worker
        </button>
        <button
          ref={stallRef}
          type="button"
          className="btn"
          aria-haspopup="dialog"
          disabled={blocked !== null || pending}
          title={blocked ?? undefined}
          onClick={() => {
            setDialog('stall');
          }}
        >
          <Icon name="database" />
          Stall database {STALL_SECONDS} s
        </button>
      </div>

      {stalled && (
        <div className="chaos__stalled" role="status">
          <span className="chaos__stalled-dot" aria-hidden="true" />
          <span>
            <b>Database stalled.</b> The task table is locked: claims, heartbeats and completions wait until it is released.
            Chaos actions are paused meanwhile.
          </span>
        </div>
      )}

      {timeline ? (
        <ChaosTimeline timeline={timeline} now={now} />
      ) : stalled ? null : (
        <p className="chaos__empty">
          Nothing injected yet. Kill a worker or stall the database and the recovery appears here, one stop per event from the
          stream, so it reads left to right.
        </p>
      )}

      {dialog === 'kill' && target && (
        <ChaosConfirm
          title={`Kill ${target.workerId}?`}
          keepLabel="Keep it running"
          confirmLabel="Kill worker"
          pendingLabel="Killing…"
          pending={kill.isPending}
          error={error}
          onConfirm={confirmKill}
          onClose={() => {
            close('kill');
          }}
        >
          <ul className="consequences">
            <li>
              <StateDot state="dead" size={22} ring={2} glyph={11} />
              <span>
                <b>The worker halts at once</b>, like a kill -9: no shutdown, and it hands back none of its leases.
              </span>
            </li>
            {onWorker.length > 0 ? (
              <li>
                <StateDot state="running" size={22} ring={2} glyph={11} />
                <span>
                  <b>
                    {onWorker.length === 1 ? '1 running task' : `${onWorker.length} running tasks`} of this run
                  </b>{' '}
                  ({listTasks(onWorker)}) {onWorker.length === 1 ? 'keeps its lease' : 'keep their leases'} until it runs out. The
                  reaper then puts {onWorker.length === 1 ? 'it' : 'them'} back in the queue as a failed attempt, and another worker
                  takes over.
                </span>
              </li>
            ) : (
              <li>
                <StateDot state="running" size={22} ring={2} glyph={11} />
                <span>
                  <b>It runs no task of this run</b>, so this run should carry on untouched. Tasks of other runs on it are
                  reclaimed the same way.
                </span>
              </li>
            )}
            <li>
              <StateDot state="retry" size={22} ring={2} glyph={11} />
              <span>
                <b>A task on its last attempt</b> is dead-lettered instead of retried.
              </span>
            </li>
          </ul>
        </ChaosConfirm>
      )}

      {dialog === 'stall' && (
        <ChaosConfirm
          title={`Stall the database for ${STALL_SECONDS} s?`}
          keepLabel="Never mind"
          confirmLabel="Stall database"
          pendingLabel="Stalling…"
          pending={stall.isPending}
          error={error}
          onConfirm={confirmStall}
          onClose={() => {
            close('stall');
          }}
        >
          <ul className="consequences">
            <li>
              <StateDot state="pending" size={22} ring={2} glyph={11} />
              <span>
                <b>The task table is locked for {STALL_SECONDS} s.</b> No claim, heartbeat or completion gets through until it is
                released, for every run, not only this one.
              </span>
            </li>
            <li>
              <StateDot state="retry" size={22} ring={2} glyph={11} />
              <span>
                <b>Every worker's database connection is cut once.</b> Workers reconnect and carry on; an attempt caught midway
                may fail and be retried.
              </span>
            </li>
            <li>
              <StateDot state="succeeded" size={22} ring={2} glyph={11} />
              <span>
                <b>Leases outlast the stall</b>, so running tasks should keep theirs.
              </span>
            </li>
          </ul>
        </ChaosConfirm>
      )}
    </section>
  );
}
