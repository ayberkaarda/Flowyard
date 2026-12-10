import { expect, test } from '@playwright/test';
import { API_TOKEN, signInAndOpen } from './signIn';

test('a running run is cancelled from its page and every unfinished stop shows Cancelled', async ({ page, request }) => {
  const name = `e2e-cancel-${Date.now().toString(36)}`;
  const definition = {
    name,
    tasks: [
      { key: 'warm-up', handler: 'echo', input: { message: 'starting' } },
      { key: 'long-sleep', handler: 'sleep', dependsOn: ['warm-up'], input: { millis: 120_000 }, maxAttempts: 1 },
      { key: 'after-sleep', handler: 'echo', dependsOn: ['long-sleep'], input: { message: 'never' } },
      { key: 'report', handler: 'echo', dependsOn: ['after-sleep'], input: { message: 'never' } },
    ],
  };

  // Without the token the API refuses; with it the workflow registers.
  const anonymous = await request.post('/api/workflows', { data: definition });
  expect(anonymous.status()).toBe(401);
  const registered = await request.post('/api/workflows', { data: definition, headers: { Authorization: `Bearer ${API_TOKEN}` } });
  expect(registered.status()).toBe(201);

  await signInAndOpen(page, `/workflows/${name}`);
  await page.getByRole('button', { name: 'Start a run' }).click();
  await expect(page).toHaveURL(/\/runs\/[0-9a-f-]{36}/);
  await expect(page.getByRole('banner').getByText('Live', { exact: true })).toBeVisible();
  await expect(page.locator('[data-task-key="long-sleep"]')).toHaveAttribute('data-state', 'RUNNING', { timeout: 30_000 });

  // Asking first: nothing happens until the operator confirms.
  await page.getByRole('button', { name: 'Cancel run' }).click();
  const dialog = page.getByRole('alertdialog', { name: 'Cancel this run?' });
  await expect(dialog).toContainText('1 running task (long-sleep)');
  await expect(dialog).toContainText("2 waiting tasks won't start");
  await dialog.getByRole('button', { name: 'Cancel run' }).click();

  await expect(page.getByRole('status').filter({ hasText: 'Run cancelled.' })).toBeVisible();
  for (const key of ['long-sleep', 'after-sleep', 'report']) {
    await expect(page.locator(`[data-task-key="${key}"]`)).toHaveAttribute('data-state', 'CANCELLED');
  }
  await expect(page.locator('[data-task-key="warm-up"]')).toHaveAttribute('data-state', 'SUCCEEDED');
  await expect(page.getByText('Cancelled', { exact: true }).first()).toBeVisible();
  await expect(page.getByRole('button', { name: 'Cancel run' })).toBeDisabled();

  // A second cancel is refused: the run is already terminal.
  const runId = /\/runs\/([0-9a-f-]{36})/.exec(page.url())?.[1] ?? '';
  const again = await request.post(`/api/runs/${runId}/cancel`, { headers: { Authorization: `Bearer ${API_TOKEN}` } });
  expect(again.status()).toBe(409);
});
