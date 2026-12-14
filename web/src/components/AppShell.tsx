import { useQueryClient } from '@tanstack/react-query';
import { useEffect } from 'react';
import { NavLink, Outlet, useMatch } from 'react-router';
import { useDeadLetters } from '../api/queries';
import { clearToken } from '../auth/token';
import { EventStream } from '../events/EventStream';
import { useStreamStatus } from '../events/streamContext';
import { ClusterSync } from '../features/cluster/ClusterSync';
import { ControlPlaneIndicator } from '../features/cluster/ControlPlaneIndicator';
import { ThemeToggle } from './ThemeToggle';
import { useToast } from './toastContext';
import { LiveDot } from './ui';

const API_TOAST = 'api-unreachable';

function LiveStatus() {
  const status = useStreamStatus();
  const toast = useToast();

  useEffect(() => {
    if (status.kind === 'reconnecting' && status.retryAt !== null) {
      const seconds = Math.max(1, Math.round((status.retryAt - Date.now()) / 1000));
      toast.show({ tone: 'error', key: API_TOAST, message: `Couldn't reach the API. Retrying in ${seconds} s.` });
    } else if (status.kind === 'live') {
      toast.clear(API_TOAST);
    }
  }, [status, toast]);

  if (status.kind === 'live') return <LiveDot>Live</LiveDot>;
  if (status.kind === 'connecting') return <LiveDot tone="paused">Connecting</LiveDot>;
  return <LiveDot tone="paused">Reconnecting</LiveDot>;
}

function DeadLetterBadge() {
  const { data } = useDeadLetters();
  const total = data?.total ?? 0;
  if (total === 0) return null;
  return (
    <span className="badge" aria-label={`${total} waiting`}>
      {total}
    </span>
  );
}

function SignOut() {
  const client = useQueryClient();
  const toast = useToast();
  return (
    <button
      type="button"
      className="btn ghost topbar__signout"
      onClick={() => {
        toast.clear();
        client.clear();
        clearToken('signed-out');
      }}
    >
      Sign out
    </button>
  );
}

export function AppShell() {
  const runMatch = useMatch('/runs/:runId');
  const runId = runMatch?.params.runId ?? null;

  return (
    <EventStream runId={runId}>
      <ClusterSync />
      <div className="app">
        <a className="skip-link" href="#main">Skip to content</a>
        <header className="topbar">
          <div className="topbar__inner">
            <NavLink to="/runs" className="brand disp" aria-label="Flowyard home">
              flowyard<span className="brand__dot" aria-hidden="true" />
            </NavLink>
            <nav className="nav" aria-label="Primary">
              <NavLink to="/runs">Runs</NavLink>
              <NavLink to="/workflows">Workflows</NavLink>
              <NavLink to="/triggers">Triggers</NavLink>
              <NavLink to="/scheduling">Scheduling</NavLink>
              <NavLink to="/workers">Workers</NavLink>
              <NavLink to="/dead-letters">
                Dead letters <DeadLetterBadge />
              </NavLink>
              <NavLink to="/internals">Internals</NavLink>
            </nav>
            <span className="grow" />
            <ThemeToggle />
            <ControlPlaneIndicator />
            <LiveStatus />
            <SignOut />
          </div>
        </header>
        <main id="main" className="page" tabIndex={-1}>
          <Outlet />
        </main>
      </div>
    </EventStream>
  );
}
