import { useEffect } from 'react';
import { NavLink, Outlet, useMatch } from 'react-router';
import { useDeadLetters } from '../api/queries';
import { EventStream } from '../events/EventStream';
import { useStreamStatus } from '../events/streamContext';
import { useTheme } from '../theme/theme';
import { Icon } from './icons';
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

function ThemeToggle() {
  const [theme, toggle] = useTheme();
  const next = theme === 'dark' ? 'light' : 'dark';
  return (
    <button type="button" className="btn ghost btn--icon" onClick={toggle} aria-label={`Switch to ${next} theme`} title={`Switch to ${next} theme`}>
      <Icon name={theme === 'dark' ? 'sun' : 'moon'} size={18} />
    </button>
  );
}

export function AppShell() {
  const runMatch = useMatch('/runs/:runId');
  const runId = runMatch?.params.runId ?? null;

  return (
    <EventStream runId={runId}>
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
              <NavLink to="/dead-letters">
                Dead letters <DeadLetterBadge />
              </NavLink>
            </nav>
            <span className="grow" />
            <ThemeToggle />
            <LiveStatus />
          </div>
        </header>
        <main id="main" className="page" tabIndex={-1}>
          <Outlet />
        </main>
      </div>
    </EventStream>
  );
}
