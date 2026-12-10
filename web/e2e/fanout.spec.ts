import { expect, test, type Page } from '@playwright/test';
import { signInAndOpen } from './signIn';

/**
 * The fanout-thumbnails example made deterministic: no task can fail, and a warm-up in front of
 * the source keeps the fan-out a placeholder long enough to be seen before it expands.
 */
function thumbnails(name: string) {
  const items = ['harbour.png', 'lighthouse.png', 'dunes.png', 'ferry.png', 'market.png', 'station.png'].map((file, i) => ({
    name: file,
    millis: 900 + i * 150,
  }));
  return {
    name,
    tasks: [
      { key: 'warm-up', handler: 'sleep', input: { millis: 2500 } },
      { key: 'list', handler: 'echo', dependsOn: ['warm-up'], input: { items } },
      {
        key: 'resize',
        handler: 'sleep',
        fanOut: { from: 'list', path: '$.items', maxItems: 50 },
        input: { millis: '${item.millis}', file: 'thumbs/${index}-${item.name}' },
        maxAttempts: 3,
      },
      { key: 'collect', handler: 'collect', dependsOn: ['resize'] },
      { key: 'publish', handler: 'echo', dependsOn: ['collect'], input: { message: 'thumbnails published' } },
    ],
  };
}

/** A copy of fanout-wide-200 with short sleeps, so two hundred children finish quickly. */
function wide(name: string, count: number) {
  return {
    name,
    tasks: [
      { key: 'list', handler: 'echo', input: { items: Array.from({ length: count }, (_, i) => ({ millis: 40 + ((i * 37) % 160) })) } },
      { key: 'resize', handler: 'sleep', fanOut: { from: 'list', path: '$.items', maxItems: count }, input: { millis: '${item.millis}' } },
      { key: 'collect', handler: 'collect', dependsOn: ['resize'] },
    ],
  };
}

async function registerAndStart(page: Page, definition: { name: string }) {
  await signInAndOpen(page, '/workflows/new');
  await page.getByRole('textbox', { name: 'Definition JSON' }).fill(JSON.stringify(definition, null, 2));
  await page.getByRole('button', { name: 'Register', exact: true }).click();
  await expect(page).toHaveURL(new RegExp(`/workflows/${definition.name}$`));
  await expect(page.getByTestId('fan-out-template')).toContainText('resize');
  await expect(page.getByRole('banner').getByText('Live', { exact: true })).toBeVisible();
  await page.getByRole('button', { name: 'Start a run' }).click();
  await expect(page).toHaveURL(/\/runs\/[0-9a-f-]{36}/);
}

test('a fan-out grows the graph live: placeholder, six children, join succeeded', async ({ page }) => {
  const definition = thumbnails(`e2e-fan-${Date.now().toString(36)}`);
  await registerAndStart(page, definition);
  // A marker on the window survives only as long as the page is not reloaded.
  await page.evaluate(() => {
    (window as Window & { __sameDocument?: boolean }).__sameDocument = true;
  });

  // Before the source returns: one dashed stop stands in for the children.
  const placeholder = page.locator('[data-fanout-key="resize"][data-fanout-status="waiting"]');
  await expect(placeholder).toBeVisible();
  await expect(page.locator('[data-task-key^="resize["]')).toHaveCount(0);
  await expect(page.locator('[data-task-key="collect"]')).toHaveAttribute('data-state', 'PENDING');

  // The source succeeds and the children appear in its place, without a reload.
  const children = page.locator('[data-task-key^="resize["]');
  await expect(children).toHaveCount(6, { timeout: 30_000 });
  await expect(placeholder).toHaveCount(0);
  expect(await page.evaluate(() => (window as Window & { __sameDocument?: boolean }).__sameDocument)).toBe(true);
  for (let i = 0; i < 6; i++) await expect(page.locator(`[data-task-key="resize[${String(i)}]"]`)).toBeVisible();

  // Children are stacked top to bottom by index.
  const tops = await Promise.all(
    Array.from({ length: 6 }, async (_, i) => (await page.locator(`[data-task-key="resize[${String(i)}]"]`).boundingBox())?.y ?? NaN),
  );
  for (let i = 1; i < tops.length; i++) expect(tops[i] ?? 0).toBeGreaterThan(tops[i - 1] ?? 0);

  // Every child, the join and the run end succeeded.
  await expect(page.locator('[data-task-key="collect"]')).toHaveAttribute('data-state', 'SUCCEEDED', { timeout: 60_000 });
  await expect(page.locator('[data-task-key="publish"]')).toHaveAttribute('data-state', 'SUCCEEDED', { timeout: 30_000 });
  await expect(page.locator('[data-task-key][data-state="SUCCEEDED"]')).toHaveCount(10);
  await expect(page.getByTestId('stat-done')).toContainText('10/10');

  // A child tells which item it is and the input rendered for it.
  await page.locator('[data-task-key="resize[3]"]').click();
  const inspector = page.getByTestId('inspector');
  await expect(inspector.getByRole('heading', { name: 'resize[3]' })).toBeVisible();
  await expect(inspector.getByTestId('fan-out-item')).toContainText('item 3 of 6');
  await expect(inspector.getByTestId('fan-out-item')).toContainText('$.items[3]');
  await expect(inspector.getByTestId('task-input')).toContainText('thumbs/3-ferry.png');

  // The join sums up its fan-in.
  await page.locator('[data-task-key="collect"]').click();
  await expect(inspector.getByTestId('fan-in')).toContainText('6/6');
});

test('a large fan-out is one group that opens into a dot per child', async ({ page }) => {
  test.setTimeout(180_000);
  const definition = wide(`e2e-fan-wide-${Date.now().toString(36)}`, 200);
  await registerAndStart(page, definition);

  const group = page.locator('button[data-fanout-key="resize"][data-group="closed"]');
  await expect(group).toBeVisible({ timeout: 30_000 });
  await expect(group).toHaveAttribute('aria-label', /resize, 200 tasks/);
  await expect(page.locator('[data-task-key^="resize["]')).toHaveCount(0);

  await group.click();
  const open = page.locator('[data-fanout-key="resize"][data-group="open"]');
  const dots = open.locator('[data-task-key^="resize["]');
  await expect(dots).toHaveCount(200);

  await open.locator('[data-task-key="resize[57]"]').click();
  const inspector = page.getByTestId('inspector');
  await expect(inspector.getByRole('heading', { name: 'resize[57]' })).toBeVisible();
  await expect(inspector.getByTestId('fan-out-item')).toContainText('item 57 of 200');

  await expect(page.locator('[data-task-key="collect"]')).toHaveAttribute('data-state', 'SUCCEEDED', { timeout: 150_000 });
  await expect(open.locator('[data-state="SUCCEEDED"]')).toHaveCount(200);

  // Collapsing gives the card back, with every child counted as done.
  await open.getByRole('button', { name: 'Collapse resize' }).click();
  await expect(group).toHaveAttribute('aria-label', /200 done/);
});

test('a fan-out reading from another fan-out is rejected with advice', async ({ page }) => {
  await signInAndOpen(page, '/workflows/new');
  await page.getByRole('textbox', { name: 'Definition JSON' }).fill(
    JSON.stringify(
      {
        name: `e2e-fan-nested-${Date.now().toString(36)}`,
        tasks: [
          { key: 'list', handler: 'echo', input: { items: [1, 2] } },
          { key: 'a', handler: 'echo', fanOut: { from: 'list' } },
          { key: 'b', handler: 'echo', fanOut: { from: 'a' } },
        ],
      },
      null,
      2,
    ),
  );
  await page.getByRole('button', { name: 'Register', exact: true }).click();
  const result = page.getByRole('alert').filter({ hasText: 'Rejected' });
  await expect(result.getByRole('heading', { name: 'A fan-out reads from another fan-out.' })).toBeVisible();
  await expect(result.getByTestId('violation').first()).toContainText('NESTED_FAN_OUT');
  await expect(result.getByTestId('violation-hint').first()).toContainText('ordinary task');
});
