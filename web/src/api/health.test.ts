import { afterEach, describe, expect, it, vi } from 'vitest';
import { HEALTH_PATH, classifyHealth, fetchHealth } from './health';

describe('classifyHealth', () => {
  it('reports UP only for a 2xx actuator UP body', () => {
    expect(classifyHealth(200, { status: 'UP' })).toBe('UP');
  });

  it('reports DOWN when actuator answers 503 with a DOWN body', () => {
    expect(classifyHealth(503, { status: 'DOWN' })).toBe('DOWN');
  });

  it('reports UNREACHABLE when the proxy answers without an actuator body', () => {
    expect(classifyHealth(502, null)).toBe('UNREACHABLE');
    expect(classifyHealth(504, '<html>Gateway Timeout</html>')).toBe('UNREACHABLE');
    expect(classifyHealth(500, null)).toBe('UNREACHABLE');
  });
});

describe('fetchHealth', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('calls the proxied actuator endpoint', async () => {
    const fetchMock = vi.fn().mockResolvedValue(
      new Response(JSON.stringify({ status: 'UP' }), { status: 200 }),
    );
    vi.stubGlobal('fetch', fetchMock);
    await expect(fetchHealth()).resolves.toBe('UP');
    expect(fetchMock).toHaveBeenCalledWith(HEALTH_PATH, expect.anything());
  });

  it('treats a network failure as UNREACHABLE', async () => {
    vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new TypeError('Failed to fetch')));
    await expect(fetchHealth()).resolves.toBe('UNREACHABLE');
  });
});
