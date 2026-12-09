import { useEffect, useRef } from 'react';
import { useLocation } from 'react-router';
import type { ClusterTiming } from '../../api/cluster';
import { Icon } from '../../components/icons';
import { Skeleton } from '../../components/ui';
import { clock, duration } from '../../domain/format';
import { useNow } from '../../hooks/useNow';
import { useClusterState } from './clusterStore';
import { formatGap, type ClusterView, type Handover } from './clusterView';

/** Without timing from the API: a crash is covered within 1 s, a silent leader within 7 s. */
const DEFAULT_TIMING: ClusterTiming = { acquireIntervalMillis: 1000, demoteAfterMillis: 4000, sessionTimeoutMillis: 6000 };

/** "just now" under 5 s (the two clocks are not the same), else "3 min 05 s ago". */
const ago = (ms: number) => (!Number.isFinite(ms) || ms < 5000 ? 'just now' : `${duration(ms)} ago`);

const seconds = (ms: number) => `${Number((ms / 1000).toFixed(1))} s`;

function Track({ gapMs, scaleMs, tickMs, estimate = false, open = false }: { gapMs: number | null; scaleMs: number; tickMs: number; estimate?: boolean; open?: boolean }) {
  const width = gapMs === null ? 0 : Math.min(1, Math.max(0, gapMs / scaleMs)) * 100;
  return (
    <span className="cp-track" aria-hidden="true">
      <span className="cp-track__tick" style={{ left: `${(tickMs / scaleMs) * 100}%` }} />
      <span className="cp-track__tick" style={{ left: '100%' }} />
      <span className={`cp-track__fill${estimate ? ' cp-track__fill--upper' : ''}${open ? ' cp-track__fill--open' : ''}`} style={{ width: `${width}%` }} />
    </span>
  );
}

function HandoverRow({ h, scaleMs, tickMs }: { h: Handover; scaleMs: number; tickMs: number }) {
  const upper = h.bound === 'upper';
  return (
    <li className="cp-ho" data-testid="handover">
      <span className="cp-ho__ep">
        {h.epoch}
        <span className="cp-tag">{clock(h.at)}</span>
      </span>
      <span className="cp-ho__who">
        <span className="mono">{h.from ?? 'unknown'}</span>
        <span aria-label="to">→</span>
        <span className="mono cp-ho__to">{h.to ?? 'unknown'}</span>
        {h.missed > 0 && <span className="cp-tag">+{h.missed} unseen</span>}
      </span>
      <Track gapMs={h.gapMs} scaleMs={scaleMs} tickMs={tickMs} estimate={upper} />
      <span
        className="cp-ho__d"
        data-testid="handover-duration"
        title={upper ? 'No gap was seen; the handover took at most this long.' : 'From the first sign of trouble to the new term.'}
      >
        {formatGap(h.gapMs, h.bound)}
      </span>
    </li>
  );
}

function Body({ view, now }: { view: ClusterView; now: number }) {
  const { snapshot, handovers, troubleSince } = view;
  const timing = snapshot.timing ?? DEFAULT_TIMING;
  const scaleMs = timing.sessionTimeoutMillis + timing.acquireIntervalMillis;
  const tickMs = timing.acquireIntervalMillis;
  const electing = snapshot.leaderInstanceId === null;
  const term = snapshot.term;
  const openGap = electing && troubleSince !== null ? Math.max(0, now - troubleSince) : null;

  return (
    <>
      <div className="cp-grid">
        <div className="cp-figs">
          <div className="stat">
            <div className="stat__num disp" data-testid="cluster-epoch">
              {term ? term.epoch.toLocaleString('en-US') : '—'}
            </div>
            <span className="label stat__label">{term ? 'epoch, terms started so far' : 'no term has started'}</span>
          </div>
          {electing ? (
            <div className="stat">
              <div className="cp-figs__sub disp cp-figs__sub--electing">Electing</div>
              <span className="label stat__label">nobody holds the lock right now</span>
            </div>
          ) : (
            <div className="stat">
              <div className="cp-figs__sub disp">{term?.since ? clock(term.since) : '—'}</div>
              <span className="label stat__label">
                {term?.since ? `leader since, ${ago(now - Date.parse(term.since))}` : 'leader since'}
              </span>
            </div>
          )}
        </div>

        <div className="cp-col">
          <h3 className="cp-col__title">
            Replicas <span>{snapshot.instances.length}</span>
          </h3>
          <table className="cp-table" aria-label="Replicas">
            <thead>
              <tr>
                <th scope="col">Instance</th>
                <th scope="col">Role</th>
                <th scope="col">Connected</th>
                <th scope="col">
                  <span className="sr-only">Served this page</span>
                </th>
              </tr>
            </thead>
            <tbody>
              {snapshot.instances.map((i) => (
                <tr key={i.instanceId} data-testid="replica">
                  <td>
                    <span className="mono cp-table__id">{i.instanceId}</span>
                  </td>
                  <td>
                    {i.role === 'leader' ? (
                      <span className="cp-role cp-role--lead">
                        <Icon name="lock" size={13} strokeWidth={1.8} />
                        Leader
                      </span>
                    ) : (
                      <span className={`cp-role${electing ? ' cp-role--wait' : ''}`}>Standby</span>
                    )}
                  </td>
                  <td className="cp-table__muted">{clock(i.connectedAt)}</td>
                  <td className="cp-tag">{i.instanceId === snapshot.servedBy ? 'served this page' : ''}</td>
                </tr>
              ))}
            </tbody>
          </table>
          {snapshot.instances.length === 0 && <p className="cp-empty">No replica holds an election connection right now.</p>}
        </div>

        <div className="cp-col">
          <h3 className="cp-col__title">
            Handovers <span>seen since this dashboard opened</span>
          </h3>
          <div className="cp-ho cp-ho--head" aria-hidden="true">
            <span>Epoch</span>
            <span>From, to</span>
            <span>Gap seen here</span>
            <span />
          </div>
          <ol className="cp-list" aria-label="Handovers">
            {openGap !== null && (
              <li className="cp-ho cp-ho--open" data-testid="handover-open">
                <span className="cp-ho__ep">
                  next
                  <span className="cp-tag">{clock(troubleSince)}</span>
                </span>
                <span className="cp-ho__who">
                  <span className="mono">{term?.instanceId ?? 'unknown'}</span>
                  <span aria-label="to">→</span>
                  <span>electing</span>
                </span>
                <Track gapMs={openGap} scaleMs={scaleMs} tickMs={tickMs} open />
                <span className="cp-ho__d">{formatGap(openGap)}</span>
              </li>
            )}
            {handovers.map((h) => (
              <HandoverRow key={h.epoch} h={h} scaleMs={scaleMs} tickMs={tickMs} />
            ))}
          </ol>
          {handovers.length === 0 && openGap === null && <p className="cp-empty">None since this dashboard opened.</p>}
        </div>
      </div>
      <p className="cp-foot">
        {snapshot.timing &&
          `Ticks mark ${seconds(tickMs)}, a crashed leader's replacement, and ${seconds(scaleMs)}, the bound for a silent one (it stops acting after ${seconds(timing.demoteAfterMillis)} and the database drops it after ${seconds(timing.sessionTimeoutMillis)}). `}
        Durations are timed by this dashboard: from the first sign of trouble to the new term, or an upper bound when it saw none.
      </p>
    </>
  );
}

/** Internals: the API replicas, which one leads and since when, and the handovers this session saw. */
export function ControlPlaneCard() {
  const { supported, view, failed } = useClusterState();
  const electing = view?.snapshot.leaderInstanceId === null;
  const now = useNow(1000, !!view);
  const ref = useRef<HTMLElement>(null);
  const location = useLocation();
  const ready = supported !== false && (view !== null || failed);

  // The shell's indicator links here.
  useEffect(() => {
    if (ready && location.hash === '#control-plane') ref.current?.scrollIntoView({ block: 'start' });
  }, [ready, location.hash]);

  if (supported === false) return null;

  return (
    <section ref={ref} id="control-plane" className={`card cp-card${electing ? ' cp-card--electing' : ''}`} aria-labelledby="control-plane-title" data-testid="control-plane-card">
      <div className="cp-card__head">
        <h2 id="control-plane-title" className="disp h-title">
          Control plane
        </h2>
        <span className="cp-card__sub">Leader election on one PostgreSQL advisory lock</span>
        <span className="grow" />
        {view?.snapshot.servedBy && (
          <span className="cp-tag">
            This page came from <span className="mono cp-card__served">{view.snapshot.servedBy}</span>
          </span>
        )}
      </div>
      {view ? (
        <Body view={view} now={now} />
      ) : failed ? (
        <p className="cp-empty">The control plane could not be read. It is read again every few seconds.</p>
      ) : (
        <div aria-busy="true" style={{ display: 'flex', gap: 40 }}>
          <Skeleton width={180} height={120} />
          <Skeleton width="100%" height={120} />
        </div>
      )}
    </section>
  );
}
