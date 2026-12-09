import { expect, test } from '@playwright/test';
import { auth, readCluster } from './cluster';
import { apiContainerOf, killContainer, startContainer } from './docker';
import { signInAndOpen } from './signIn';

/**
 * Runs only against the stack started with compose.ha.yml (two API replicas behind the dashboard's proxy):
 * FLOWYARD_HA=true pnpm e2e. It kills the leading replica's container with SIGKILL while a run is in flight
 * and checks that the shell names the other replica, the Internals card records the handover with its
 * duration, and the run still succeeds. The killed replica is started again afterwards.
 */
test.skip(process.env.FLOWYARD_HA !== 'true', 'needs the stack started with compose.ha.yml and FLOWYARD_HA=true');

test('the dashboard follows a leader failover and a run started before it still succeeds', async ({ page, request }) => {
  test.setTimeout(240_000);

  await expect.poll(async () => {
    const c = await readCluster(request);
    return c.leaderInstanceId !== null && c.instances.length >= 2;
  }, { timeout: 60_000 }).toBe(true);
  const before = await readCluster(request);
  const leader = before.leaderInstanceId ?? '';
  const survivor = before.instances.find((i) => i.instanceId !== leader)?.instanceId ?? '';
  expect(survivor).not.toBe('');
  const epoch = before.term?.epoch ?? 0;

  // A run that is still going when the leader dies.
  const name = `e2e-failover-${Date.now().toString(36)}`;
  const definition = {
    name,
    tasks: [
      { key: 'before', handler: 'echo', input: { message: 'leader up' } },
      { key: 'across', handler: 'sleep', dependsOn: ['before'], input: { millis: 8000 } },
      { key: 'after', handler: 'echo', dependsOn: ['across'], input: { message: 'leader replaced' } },
    ],
  };
  expect((await request.post('/api/workflows', { data: definition, headers: auth })).status()).toBe(201);
  const started = await request.post(`/api/workflows/${name}/runs`, { headers: auth });
  expect(started.status()).toBe(201);
  const runId = ((await started.json()) as { id: string }).id;

  await signInAndOpen(page, '/internals');
  const indicator = page.getByTestId('control-plane-indicator');
  await expect(indicator).toContainText(`Leader ${leader}`);
  await expect(indicator).toHaveAttribute('data-state', 'replicated');

  const container = apiContainerOf(leader);
  try {
    killContainer(container);

    // The shell names the survivor within a few seconds (the ADR expects about one).
    await expect(indicator).toContainText(`Leader ${survivor}`, { timeout: 20_000 });
    await expect(page.getByRole('status').filter({ hasText: `Leader is now ${survivor}` })).toBeVisible();
    const after = await readCluster(request);
    expect(after.leaderInstanceId).toBe(survivor);
    expect(after.term?.epoch ?? 0).toBeGreaterThan(epoch);

    // The card records the handover, old to new, with how long it took.
    const card = page.getByRole('region', { name: 'Control plane' });
    const handover = card.getByTestId('handover').first();
    await expect(handover).toContainText(`${leader}→${survivor}`);
    await expect(handover.getByTestId('handover-duration')).toHaveText(/^(≤ )?(< )?\d+(\.\d)? s$|^\d+ min \d{2} s$/);

    // The run keeps going on the survivor's watch and finishes. Right after the kill the proxy can still
    // answer one request with its own 502 page while it re-resolves the replicas: read again.
    await expect
      .poll(
        async () => {
          const answer = await request.get(`/api/runs/${runId}`, { headers: auth });
          return answer.ok() ? ((await answer.json()) as { state: string }).state : `HTTP ${answer.status()}`;
        },
        { timeout: 120_000, intervals: [1000] },
      )
      .toBe('SUCCEEDED');
  } finally {
    startContainer(container);
    // Leave the stack as it was found for the specs that follow: both replicas back.
    await expect
      .poll(async () => {
        try {
          return (await readCluster(request)).instances.length;
        } catch {
          return 0;
        }
      }, { timeout: 120_000, intervals: [2000] })
      .toBeGreaterThanOrEqual(before.instances.length);
  }
});
