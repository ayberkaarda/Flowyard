/**
 * The weighted max-min fair division the API computes for the overview (ADR 0010, "API"), redone
 * here for every sample of the series so the chart can draw a tenant's fair share over time.
 * Progressive filling: every tenant with demand (running + available) is filled in proportion to
 * its weight until it reaches its demand or the slots run out; what a tenant cannot use goes to
 * the others.
 */

export interface Demand {
  tenant: string;
  weight: number;
  /** running + available; a tenant without demand gets 0. */
  demand: number;
}

const EPS = 1e-9;

export function waterFill(rows: readonly Demand[], total: number): Map<string, number> {
  const out = new Map<string, number>();
  const open = new Map<string, Demand>();
  for (const row of rows) {
    out.set(row.tenant, 0);
    if (row.demand > 0) open.set(row.tenant, { ...row, weight: Math.max(1, row.weight) });
  }
  let left = total;
  while (left > EPS && open.size > 0) {
    let weightSum = 0;
    for (const d of open.values()) weightSum += d.weight;
    // The tightest tenant decides how far every tenant can be filled in this round.
    let step = left / weightSum;
    for (const d of open.values()) step = Math.min(step, (d.demand - (out.get(d.tenant) ?? 0)) / d.weight);
    const full: string[] = [];
    for (const d of open.values()) {
      const add = step * d.weight;
      const now = (out.get(d.tenant) ?? 0) + add;
      out.set(d.tenant, now);
      left -= add;
      if (d.demand - now <= EPS) full.push(d.tenant);
    }
    for (const tenant of full) open.delete(tenant);
    if (full.length === 0) break;
  }
  return out;
}

/** Fair slots of every tenant of one sample, from the sample's own weights and running total. */
export function fairOfSample(sample: { runningTotal: number; tenants: readonly { tenant: string; weight: number; running: number; available: number }[] }): Map<string, number> {
  return waterFill(
    sample.tenants.map((t) => ({ tenant: t.tenant, weight: t.weight, demand: t.running + t.available })),
    sample.runningTotal,
  );
}
