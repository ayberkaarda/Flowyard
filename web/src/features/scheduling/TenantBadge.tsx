import type { ReactNode } from 'react';
import { Link } from 'react-router';
import { Icon } from '../../components/icons';
import { tenantColor, slotOf, type Palette } from './palette';
import { schedulingHref } from './useTenantPalette';
import './scheduling.css';

export function TenantSwatch({ palette, tenant, idle = false }: { palette: Palette; tenant: string; idle?: boolean }) {
  const named = !!slotOf(palette, tenant);
  return (
    <span
      className={`tsw${idle && !named ? ' tsw--idle' : ''}`}
      style={{ background: tenantColor(palette, tenant) }}
      aria-hidden="true"
      data-slot={slotOf(palette, tenant) ?? 'grey'}
    />
  );
}

/** The tenant as a badge that opens Scheduling with that tenant selected. */
export function TenantLink({ tenant, palette }: { tenant: string; palette: Palette }) {
  return (
    <Link className="tn" to={schedulingHref(tenant)} title={`Open Scheduling, filtered to ${tenant}`} aria-label={`Tenant ${tenant}, open Scheduling`}>
      <TenantSwatch palette={palette} tenant={tenant} />
      <span>{tenant}</span>
    </Link>
  );
}

export function TenantTag({ tenant, palette, idle = false }: { tenant: string; palette: Palette; idle?: boolean }) {
  return (
    <span className="tn">
      <TenantSwatch palette={palette} tenant={tenant} idle={idle} />
      <span>{tenant}</span>
    </span>
  );
}

export function PriorityBadge({ priority, bare = false }: { priority: number; bare?: boolean }) {
  return (
    <span className="prio" aria-label={`Priority ${priority}`}>
      {!bare && 'Priority '}
      <b>{priority}</b>
    </span>
  );
}

/** "Priority orders runs within tenant X only." Shown wherever a priority is set (ADR 0010, D4). */
export function WithinTenantNote({ tenant, priority, children }: { tenant: string; priority?: number | null; children?: ReactNode }) {
  return (
    <div className="within" data-testid="within-tenant-note">
      <Icon name="info" size={16} strokeWidth={1.8} />
      <span>
        {priority === undefined || priority === null ? 'Priority' : `Priority ${priority}`} orders runs <b>within tenant {tenant} only</b>.{' '}
        {children ?? 'Other tenants share the workers by weight, whatever their priority.'}
      </span>
    </div>
  );
}
