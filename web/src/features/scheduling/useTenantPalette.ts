import { useSchedulingOverview } from '../../api/scheduling';
import type { Palette } from './palette';

const EMPTY: Palette = Object.freeze(Object.create(null) as Palette);

/** The tenant colours of the latest overview (read now and then; every tenant grey without one). */
export function useTenantPalette(): Palette {
  const overview = useSchedulingOverview();
  return overview.data?.palette ?? EMPTY;
}

/** Scheduling with one tenant selected. */
export function schedulingHref(tenant: string): string {
  return `/scheduling?tenant=${encodeURIComponent(tenant)}`;
}
