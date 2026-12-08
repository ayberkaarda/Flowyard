import { describe, expect, it } from 'vitest';
import { DEFAULT_LEASE_MS, backoffSecondsLeft, leaseView } from './lease';

const T0 = Date.parse('2026-12-08T14:02:44.000Z');
const iso = (ms: number) => new Date(T0 + ms).toISOString();

describe('leaseView', () => {
  it('counts down from the observed renewal', () => {
    const lease = { leaseUntil: iso(30_000), leaseRenewedAt: iso(0) };
    const at7 = leaseView(lease, T0 + 7_000);
    expect(at7).toMatchObject({ seconds: 23, totalMs: 30_000, expired: false });
    expect(at7?.fraction).toBeCloseTo(23 / 30, 5);
  });

  it('rounds partial seconds up so it never shows 0 too early', () => {
    const view = leaseView({ leaseUntil: iso(30_000), leaseRenewedAt: iso(0) }, T0 + 29_100);
    expect(view?.seconds).toBe(1);
    expect(view?.expired).toBe(false);
  });

  it('refills when a heartbeat moves the lease forward', () => {
    const before = leaseView({ leaseUntil: iso(30_000), leaseRenewedAt: iso(0) }, T0 + 10_000);
    const after = leaseView({ leaseUntil: iso(40_000), leaseRenewedAt: iso(10_000) }, T0 + 10_000);
    expect(before?.seconds).toBe(20);
    expect(after?.seconds).toBe(30);
    expect(after?.fraction).toBe(1);
  });

  it('assumes the default lease length when no renewal was seen', () => {
    const view = leaseView({ leaseUntil: iso(15_000), leaseRenewedAt: null }, T0);
    expect(view?.totalMs).toBe(DEFAULT_LEASE_MS);
    expect(view?.fraction).toBe(0.5);
  });

  it('reports an expired lease at zero, never negative', () => {
    const view = leaseView({ leaseUntil: iso(0), leaseRenewedAt: iso(-30_000) }, T0 + 5_000);
    expect(view).toMatchObject({ remainingMs: 0, seconds: 0, fraction: 0, expired: true });
  });

  it('has nothing to show without a lease', () => {
    expect(leaseView({ leaseUntil: null, leaseRenewedAt: null }, T0)).toBeNull();
  });
});

describe('backoffSecondsLeft', () => {
  it('counts down to availability and then clears', () => {
    expect(backoffSecondsLeft(iso(8_000), T0)).toBe(8);
    expect(backoffSecondsLeft(iso(8_000), T0 + 7_500)).toBe(1);
    expect(backoffSecondsLeft(iso(8_000), T0 + 8_000)).toBeNull();
    expect(backoffSecondsLeft(null, T0)).toBeNull();
  });
});
