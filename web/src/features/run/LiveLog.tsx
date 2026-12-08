import { useLayoutEffect, useRef, useState } from 'react';
import { useTaskLogs } from '../../api/queries';
import type { RunTask } from '../../api/types';
import { LiveDot } from '../../components/ui';
import { Icon } from '../../components/icons';
import { clock, secondsLeft } from '../../domain/format';
import { useStreamStatus } from '../../events/streamContext';

const levelClass = (level: string) => (level.startsWith('WARN') ? 'lv w' : level.startsWith('ERR') ? 'lv e' : 'lv');

/**
 * The selected task's log: stored lines are paged in from REST, new ones arrive on the event
 * stream. It follows the tail while scrolled to the bottom and stops following when you scroll up.
 * Mount it with `key={task.id}` so switching tasks starts from a clean state.
 */
export function LiveLog({ task, now }: { task: RunTask; now: number }) {
  const logs = useTaskLogs(task.id);
  const status = useStreamStatus();
  const [attemptFilter, setAttemptFilter] = useState<'all' | 'current'>('all');
  const [following, setFollowing] = useState(true);
  const box = useRef<HTMLDivElement>(null);

  const lines = logs.data ?? [];
  const current = task.attempt;
  const shown = attemptFilter === 'all' ? lines : lines.filter((l) => l.attempt === current);
  const lastId = shown.length ? (shown[shown.length - 1]?.id ?? 0) : 0;

  useLayoutEffect(() => {
    const el = box.current;
    if (el && following) el.scrollTop = el.scrollHeight;
  }, [lastId, following]);

  const live = status.kind === 'live';
  const settled = task.state === 'SUCCEEDED' || task.state === 'DEAD' || task.state === 'UPSTREAM_FAILED' || task.state === 'CANCELLED';
  const retryIn = status.kind === 'reconnecting' && status.retryAt ? secondsLeft(status.retryAt - now) : null;

  return (
    <section className="card logcard" aria-label="Live log">
      <div className="logcard__head">
        <h2 className="disp">Live log</h2>
        {settled ? (
          <span className="faint" style={{ fontSize: 13, fontWeight: 500 }}>
            Finished
          </span>
        ) : (
          <LiveDot tone={live && following ? 'live' : 'paused'}>{!live ? 'Paused' : following ? 'Following' : 'Scrolled back'}</LiveDot>
        )}
        <span className="grow" />
        {current >= 1 && (
          <div className="seg" role="group" aria-label="Attempts shown">
            <button
              type="button"
              aria-pressed={attemptFilter === 'all'}
              onClick={() => {
                setAttemptFilter('all');
              }}
            >
              All attempts
            </button>
            <button
              type="button"
              aria-pressed={attemptFilter === 'current'}
              onClick={() => {
                setAttemptFilter('current');
              }}
            >
              Attempt {current}
            </button>
          </div>
        )}
      </div>

      {shown.length === 0 ? (
        <div className="log-empty" aria-busy={logs.isPending}>
          {logs.isError ? (
            <span>The log couldn't be loaded.</span>
          ) : (
            <>
              <LiveDot tone={live ? 'live' : 'paused'}>{logs.isPending ? 'Loading the log' : 'Waiting for the first line'}</LiveDot>
              <span>
                {task.state === 'RUNNING' && task.startedAt
                  ? `${task.key} was claimed ${secondsLeft(now - Date.parse(task.startedAt))} s ago`
                  : task.attempt === 0
                    ? `${task.key} hasn't started yet; lines appear as soon as a worker claims it.`
                    : 'No lines for this attempt.'}
              </span>
            </>
          )}
        </div>
      ) : (
        <div
          ref={box}
          className="log"
          role="log"
          aria-live="polite"
          aria-label={`Log of ${task.key}`}
          tabIndex={0}
          onScroll={(e) => {
            const el = e.currentTarget;
            setFollowing(el.scrollHeight - el.scrollTop - el.clientHeight < 24);
          }}
        >
          {shown.map((line) => {
            const fresh = ' fresh';
            const message = line.attempt === current ? 'm0' : 'm1';
            return (
              <div key={line.id} style={{ display: 'contents' }} data-log-id={line.id}>
                <span className={`t${fresh}`}>{clock(line.ts)}</span>
                <span className={`${levelClass(line.level)}${fresh}`}>{line.level.slice(0, 5)}</span>
                <span className={`${message}${fresh}`}>{line.message}</span>
              </div>
            );
          })}
        </div>
      )}

      {status.kind === 'reconnecting' && (
        <div className="banner banner--warn" role="status">
          <Icon name="retry" />
          {retryIn ? `Live updates paused. Reconnecting in ${retryIn} s` : 'Live updates paused. Reconnecting…'}
        </div>
      )}
    </section>
  );
}
