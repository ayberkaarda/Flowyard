import { describe, expect, it } from 'vitest';
import type { AttemptSummary } from '../../api/types';
import { attemptSpanMs, outcomeView } from './attempts';

const attempt = (over: Partial<AttemptSummary>): AttemptSummary => ({
  attempt: 1,
  firstTs: '2026-12-08T13:00:37.000Z',
  lastTs: '2026-12-08T13:00:37.300Z',
  workerId: 'worker-2',
  outcome: null,
  reason: null,
  ...over,
});

describe('attempt outcomes', () => {
  it('names each recorded outcome', () => {
    expect(outcomeView(attempt({ outcome: 'SUCCEEDED' }), true, 'SUCCEEDED', 3)).toEqual({ display: 'succeeded', label: 'Succeeded' });
    expect(outcomeView(attempt({ outcome: 'FAILED', reason: 'HANDLER_ERROR' }), false, 'DEAD', 3)).toEqual({ display: 'retry', label: 'Failed, retried' });
    expect(outcomeView(attempt({ attempt: 3, outcome: 'DEAD' }), true, 'DEAD', 3)).toEqual({ display: 'dead', label: 'Failed, out of attempts' });
    expect(outcomeView(attempt({ outcome: 'FAILED', reason: 'LEASE_EXPIRED' }), false, 'RUNNING', 3)).toEqual({ display: 'ready', label: 'Reclaimed' });
    expect(outcomeView(attempt({ outcome: 'RUNNING' }), true, 'RUNNING', 3)).toEqual({ display: 'running', label: 'Running' });
  });

  it('measures an attempt from its first to its last log line', () => {
    expect(attemptSpanMs(attempt({}))).toBe(300);
    expect(attemptSpanMs(attempt({ lastTs: null }))).toBeNull();
  });
});
