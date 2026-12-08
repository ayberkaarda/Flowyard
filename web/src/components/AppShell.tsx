import type { ComponentType, SVGProps } from 'react';
import { NavLink, Outlet } from 'react-router';
import { ApiStatus } from './ApiStatus';
import { BrandMark, DeadLetterIcon, RunsIcon, WorkflowsIcon } from './icons';

interface NavItem {
  to: string;
  label: string;
  icon: ComponentType<SVGProps<SVGSVGElement>>;
}

const NAV_ITEMS: NavItem[] = [
  { to: '/runs', label: 'Runs', icon: RunsIcon },
  { to: '/workflows', label: 'Workflows', icon: WorkflowsIcon },
  { to: '/dead-letters', label: 'Dead letters', icon: DeadLetterIcon },
];

export function AppShell() {
  return (
    <div className="shell">
      <a className="skip-link" href="#main">
        Skip to content
      </a>
      <aside className="sidebar">
        <div className="sidebar__brand">
          <BrandMark className="sidebar__mark" />
          <span className="sidebar__name">Flowyard</span>
        </div>
        <nav className="sidebar__nav" aria-label="Primary">
          <span className="sidebar__overline">Operate</span>
          <ul>
            {NAV_ITEMS.map(({ to, label, icon: Icon }) => (
              <li key={to}>
                <NavLink to={to} className="nav-link">
                  <Icon className="nav-link__icon" />
                  {label}
                </NavLink>
              </li>
            ))}
          </ul>
        </nav>
        <div className="sidebar__footer">
          <ApiStatus />
        </div>
      </aside>
      <main id="main" className="main" tabIndex={-1}>
        <Outlet />
      </main>
    </div>
  );
}
