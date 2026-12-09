import { expect, test } from '@playwright/test';
import { readCluster } from './cluster';
import { signInAndOpen } from './signIn';

/** Works against one replica (the default stack) and against several (compose.ha.yml). */
test('the shell names the control-plane leader and Internals lists the replicas', async ({ page, request }) => {
  // Wait for a settled control plane: someone leads and every replica is listed.
  await expect.poll(async () => (await readCluster(request)).leaderInstanceId, { timeout: 30_000 }).not.toBeNull();
  const cluster = await readCluster(request);
  const leader = cluster.leaderInstanceId ?? '';
  const replicas = cluster.instances.length;

  await signInAndOpen(page, '/runs');
  const indicator = page.getByTestId('control-plane-indicator');
  await expect(indicator).toContainText(`Leader ${leader}`);
  await expect(indicator).toHaveAttribute('data-state', replicas > 1 ? 'replicated' : 'single');
  await expect(indicator.locator('.cp__pips i')).toHaveCount(Math.min(replicas, 5));

  // The pill leads to the card.
  await indicator.click();
  await expect(page).toHaveURL(/\/internals#control-plane$/);
  const card = page.getByRole('region', { name: 'Control plane' });
  await expect(card).toBeVisible();
  await expect(card.getByTestId('replica')).toHaveCount(replicas);
  await expect(card.getByTestId('replica').filter({ hasText: leader })).toContainText('Leader');
  if (cluster.term) await expect(card.getByTestId('cluster-epoch')).toHaveText(String(cluster.term.epoch));
  // Whichever replica answered the card's read says so on one row.
  await expect(card.getByText('served this page', { exact: true })).toHaveCount(1);
  await expect(card).toContainText('This page came from');
});
