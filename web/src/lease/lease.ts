import { secondsLeft } from '../domain/format';

/** Matches the worker defaults (lease 30 s, heartbeat every 10 s) for when no renewal was observed. */
export const DEFAULT_LEASE_MS = 30_000;

export interface LeaseInputs {
  leaseUntil: string | null;
  /** When the current lease was taken or last renewed, if the event stream told us. */
  leaseRenewedAt: string | null;
}

export interface LeaseView {
  /** Milliseconds left, never negative. */
  remainingMs: number;
  /** Whole seconds left, rounded up: what the big numeral shows. */
  seconds: number;
  /** Length of the current lease window. */
  totalMs: number;
  /** 0..1 share of the window that is left: the bar width. */
  fraction: number;
  expired: boolean;
}

const parse = (iso: string | null): number => (iso ? Date.parse(iso) : NaN);

/**
 * Countdown for a running task's lease. The window starts at the last observed renewal, so the
 * bar refills on every heartbeat; without one it assumes the default lease length.
 */
export function leaseView(lease: LeaseInputs, now: number, defaultLeaseMs = DEFAULT_LEASE_MS): LeaseView | null {
  const until = parse(lease.leaseUntil);
  if (!Number.isFinite(until)) return null;
  const remainingMs = Math.max(0, until - now);
  const renewed = parse(lease.leaseRenewedAt);
  const observed = Number.isFinite(renewed) ? until - renewed : NaN;
  const totalMs = Number.isFinite(observed) && observed > 0 ? Math.max(observed, remainingMs) : Math.max(defaultLeaseMs, remainingMs);
  return {
    remainingMs,
    seconds: secondsLeft(remainingMs),
    totalMs,
    fraction: totalMs > 0 ? Math.min(1, remainingMs / totalMs) : 0,
    expired: remainingMs <= 0,
  };
}

/** Seconds until a backed-off task may be claimed again, or null when it already may. */
export function backoffSecondsLeft(availableAt: string | null, now: number): number | null {
  const at = parse(availableAt);
  if (!Number.isFinite(at) || at <= now) return null;
  return secondsLeft(at - now);
}
