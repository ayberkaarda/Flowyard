import { expect, test } from '@playwright/test';
import { API_TOKEN, signInAndOpen } from './signIn';

test('the internals page explains the claim plan and can run it again', async ({ page, request }) => {
  const answer = await request.get('/api/internals/claim-plan', { headers: { Authorization: `Bearer ${API_TOKEN}` } });
  expect(answer.status()).toBe(200);
  const body = (await answer.json()) as { usesPartialIndex: boolean };

  await signInAndOpen(page, '/runs');
  await page.getByRole('navigation', { name: 'Primary' }).getByRole('link', { name: 'Internals' }).click();
  await expect(page).toHaveURL(/\/internals$/);
  await expect(page.getByRole('heading', { level: 1, name: 'Is the claim using the index?' })).toBeVisible();

  // The verdict follows the API's own reading of the plan.
  const badge = page.getByTestId('partial-index-badge');
  await expect(badge).toContainText(body.usesPartialIndex ? 'Uses partial index' : 'Not using');
  await expect(page.getByText(body.usesPartialIndex ? 'Yes.' : 'No.', { exact: true })).toBeVisible();

  const plan = page.getByRole('table', { name: 'Query plan' });
  await expect(plan.locator('tbody tr').first()).toBeVisible();
  await expect(plan).toContainText('task_instance');
  await expect(page.getByRole('region', { name: 'Claim SQL' })).toContainText('SKIP LOCKED');

  // Refresh runs EXPLAIN again.
  const again = page.waitForResponse((r) => r.url().endsWith('/api/internals/claim-plan') && r.status() === 200);
  await page.getByRole('button', { name: 'Refresh' }).click();
  await again;
  await expect(badge).toBeVisible();
});
