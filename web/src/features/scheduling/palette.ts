/**
 * Tenant colours. The five busiest tenants with work get a named colour (--fy-t1 .. --fy-t5); every
 * other tenant, the pre-upgrade `default` tenant and idle tenants are grey. Colours stick: a tenant
 * keeps its colour from one poll to the next while it stays among the five, so bands do not swap
 * colour when two tenants trade places; a freed colour goes to the next tenant that needs one.
 */

export const NAMED_SLOTS = ['t1', 't2', 't3', 't4', 't5'] as const;
export type Slot = (typeof NAMED_SLOTS)[number];

/** tenant -> named slot; tenants not in it are grey. */
export type Palette = Readonly<Record<string, Slot>>;

/** Runs from before the upgrade carry this tenant (ADR 0010, D8). */
export const DEFAULT_TENANT = 'default';

interface Busy {
  tenant: string;
  running: number;
  available: number;
}

/** Busiest first: running, then available, then by name so the order is stable. */
export function rankTenants<T extends Busy>(tenants: readonly T[]): T[] {
  return [...tenants].sort((a, b) => b.running - a.running || b.available - a.available || a.tenant.localeCompare(b.tenant));
}

export function assignPalette(tenants: readonly Busy[], previous: Palette | null): Palette {
  // An idle pass (nothing running or ready) keeps the colours: a one-sample lull must not reshuffle them.
  if (previous && !tenants.some((t) => t.tenant !== DEFAULT_TENANT && t.running + t.available > 0)) return previous;
  const top = rankTenants(tenants.filter((t) => t.tenant !== DEFAULT_TENANT && t.running + t.available > 0))
    .slice(0, NAMED_SLOTS.length)
    .map((t) => t.tenant);
  // Prototype-free: `constructor` is a valid tenant name.
  const out = Object.create(null) as Record<string, Slot>;
  const taken = new Set<Slot>();
  for (const tenant of top) {
    const kept = previous && Object.hasOwn(previous, tenant) ? previous[tenant] : undefined;
    if (kept && !taken.has(kept)) {
      out[tenant] = kept;
      taken.add(kept);
    }
  }
  const free = NAMED_SLOTS.filter((s) => !taken.has(s));
  for (const tenant of top) {
    if (Object.hasOwn(out, tenant)) continue;
    const slot = free.shift();
    if (slot) out[tenant] = slot;
  }
  return out;
}

export function slotOf(palette: Palette | null | undefined, tenant: string): Slot | null {
  return palette && Object.hasOwn(palette, tenant) ? (palette[tenant] ?? null) : null;
}

/** The CSS colour of a tenant's swatch or band. */
export function tenantColor(palette: Palette | null | undefined, tenant: string): string {
  const slot = slotOf(palette, tenant);
  return slot ? `var(--fy-${slot})` : 'var(--fy-t-idle)';
}
