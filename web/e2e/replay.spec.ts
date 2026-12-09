import { expect, test, type Page } from '@playwright/test';
import { API_TOKEN, signInAndOpen } from './signIn';

/**
 * A fan-out of three where the middle child always fails: it is retried once (attempt 1 ends
 * RETRY with HANDLER_ERROR), dies on attempt 2, and the join is blocked. The run comes to rest
 * FAILED, which makes it a source for "Re-run from here".
 */
function failingFanOut(name: string) {
  return {
    name,
    tasks: [
      { key: 'list', handler: 'echo', input: { items: [{ p: 0 }, { p: 1 }, { p: 0 }] } },
      {
        key: 'resize',
        handler: 'fail.randomly',
        fanOut: { from: 'list', path: '$.items', maxItems: 10 },
        input: { p: '${item.p}' },
        maxAttempts: 2,
      },
      { key: 'collect', handler: 'collect', dependsOn: ['resize'] },
    ],
  };
}

function chain(name: string) {
  return {
    name,
    tasks: [
      { key: 'first', handler: 'sleep', input: { millis: 1500 } },
      { key: 'second', handler: 'sleep', dependsOn: ['first'], input: { millis: 1500 } },
      { key: 'third', handler: 'echo', dependsOn: ['second'], input: { message: 'done' } },
    ],
  };
}

async function registerAndStart(page: Page, definition: { name: string }): Promise<string> {
  await signInAndOpen(page, '/workflows/new');
  await page.getByRole('textbox', { name: 'Definition JSON' }).fill(JSON.stringify(definition, null, 2));
  await page.getByRole('button', { name: 'Register', exact: true }).click();
  await expect(page).toHaveURL(new RegExp(`/workflows/${definition.name}$`));
  await page.getByRole('button', { name: 'Start a run' }).click();
  await expect(page).toHaveURL(/\/runs\/[0-9a-f-]{36}/);
  return /\/runs\/([0-9a-f-]{36})/.exec(page.url())?.[1] ?? '';
}

/** key -> data-state of every task stop on the graph. */
async function graphStates(page: Page): Promise<Record<string, string>> {
  return page.locator('.metro [data-task-key]').evaluateAll((nodes) =>
    Object.fromEntries(nodes.map((n) => [(n as HTMLElement).dataset.taskKey ?? '', (n as HTMLElement).dataset.state ?? ''])),
  );
}

const slider = (page: Page) => page.getByRole('slider', { name: 'Change' });

async function position(page: Page): Promise<number> {
  return Number(await slider(page).getAttribute('aria-valuenow'));
}

test('replays a finished fan-out run and re-runs it from the join', async ({ page }) => {
  const runId = await registerAndStart(page, failingFanOut(`e2e-replay-${Date.now().toString(36)}`));

  // The run comes to rest: the middle child dead after its retry, the join blocked.
  await expect(page.locator('[data-task-key="resize[1]"]')).toHaveAttribute('data-state', 'DEAD', { timeout: 60_000 });
  await expect(page.locator('[data-task-key="collect"]')).toHaveAttribute('data-state', 'UPSTREAM_FAILED');
  await expect(page.locator('[data-task-key="resize[0]"]')).toHaveAttribute('data-state', 'SUCCEEDED');
  await expect(page.locator('[data-task-key="resize[2]"]')).toHaveAttribute('data-state', 'SUCCEEDED');
  const live = await graphStates(page);

  await page.getByTestId('mode-replay').click();
  await expect(slider(page)).toBeVisible({ timeout: 15_000 });
  // The history settles shortly after the run: wait until the last position shows the run failed.
  await expect(page.getByTestId('replay-run-state')).toHaveAttribute('data-state', 'FAILED', { timeout: 15_000 });

  // Position 1: the root is ready, the join pending, the fan-out still a placeholder.
  await slider(page).focus();
  await page.keyboard.press('Home');
  await expect(slider(page)).toHaveAttribute('aria-valuenow', '1');
  await expect(page.locator('[data-task-key="list"]')).toHaveAttribute('data-state', 'READY');
  await expect(page.locator('[data-task-key="collect"]')).toHaveAttribute('data-state', 'PENDING');
  await expect(page.locator('[data-task-key^="resize["]')).toHaveCount(0);

  // Step to the fan-out transaction: the source succeeded and the three children appear together.
  const last = Number(await slider(page).getAttribute('aria-valuemax'));
  let expansion = 0;
  for (let p = 2; p <= last; p++) {
    await page.keyboard.press('ArrowRight');
    await expect(slider(page)).toHaveAttribute('aria-valuenow', String(p));
    if ((await page.locator('[data-task-key^="resize["]').count()) > 0) {
      expansion = p;
      break;
    }
  }
  expect(expansion).toBeGreaterThan(1);
  await expect(page.locator('[data-task-key^="resize["]')).toHaveCount(3);
  await expect(page.locator('[data-task-key="list"]')).toHaveAttribute('data-state', 'SUCCEEDED');
  await expect(page.locator('[data-testid="replay-entry"][data-kind="FAN_OUT_EXPANDED"]')).toHaveCount(1);
  for (let i = 0; i < 3; i++) await expect(page.locator(`[data-task-key="resize[${String(i)}]"]`)).toHaveAttribute('data-state', 'READY');

  // Step on to the retry: its outcome and error are in the readout.
  let retry = 0;
  for (let p = expansion + 1; p <= last; p++) {
    await page.keyboard.press('ArrowRight');
    await expect(slider(page)).toHaveAttribute('aria-valuenow', String(p));
    const outcomes = await page.getByTestId('replay-outcome').allTextContents();
    if (outcomes.some((o) => o.includes('failed: HANDLER_ERROR, retry scheduled'))) {
      retry = p;
      break;
    }
  }
  expect(retry).toBeGreaterThan(expansion);
  await expect(page.getByTestId('replay-outcome').filter({ hasText: 'retry scheduled' })).toContainText('Attempt 1');
  await page.locator('.rp-det summary').first().click();
  await expect(page.getByTestId('replay-error').first()).toContainText('random failure');
  await expect(page.locator('[data-task-key="resize[1]"]')).toHaveAttribute('data-changed', 'true');

  // Play at 50x from the start: it reaches the end and the graph equals the live view.
  await slider(page).focus();
  await page.keyboard.press('Home');
  await page.getByRole('button', { name: '50×' }).click();
  await page.getByRole('button', { name: 'Play', exact: true }).click();
  await expect(slider(page)).toHaveAttribute('aria-valuenow', String(last), { timeout: 30_000 });
  await expect(page.getByRole('button', { name: 'Play', exact: true })).toBeVisible();
  expect(await graphStates(page)).toEqual(live);

  // Re-run from the join: the plan, then a double submit that makes one run.
  // The live view may already have picked the join; a second click would unselect it.
  const join = page.locator('[data-task-key="collect"]');
  if ((await join.getAttribute('aria-pressed')) !== 'true') await join.click();
  await expect(join).toHaveAttribute('aria-pressed', 'true');
  await page.getByTestId('replay-task').getByRole('button', { name: 'Re-run from here' }).click();
  const dialog = page.getByTestId('rerun-dialog');
  await expect(dialog.getByTestId('rerun-counts')).toBeVisible();
  await expect(dialog.getByTestId('rerun-group-COPY')).toContainText('list');
  await expect(dialog.getByTestId('rerun-group-COPY')).toContainText('resize[0]');
  await expect(dialog.getByTestId('rerun-group-COPY')).toContainText('resize[2]');
  await expect(dialog.getByTestId('rerun-group-RUN')).toContainText('resize[1]');
  await expect(dialog.getByTestId('rerun-group-RERUN')).toContainText('collect');
  await expect(dialog.locator('[data-plan="COPY"][data-task-key="list"]')).toBeVisible();
  // Two clicks in the same task, before the button can disable itself: two requests, one key.
  const posts: { key: string; body: string }[] = [];
  page.on('request', (request) => {
    if (request.method() === 'POST' && request.url().endsWith(`/runs/${runId}/rerun`)) {
      posts.push({ key: request.headers()['idempotency-key'] ?? '', body: request.postData() ?? '' });
    }
  });
  await dialog.getByTestId('rerun-submit').evaluate((button: HTMLButtonElement) => {
    button.click();
    button.click();
  });
  await expect(page).toHaveURL((url) => /\/runs\/[0-9a-f-]{36}$/.test(url.pathname) && !url.pathname.endsWith(runId), { timeout: 15_000 });
  const newRunId = /\/runs\/([0-9a-f-]{36})/.exec(page.url())?.[1] ?? '';
  expect(newRunId).not.toBe(runId);
  await expect(page.getByTestId('rerun-of')).toContainText('from collect');
  for (const key of ['list', 'resize[0]', 'resize[2]']) await expect(page.locator(`[data-task-key="${key}"]`)).toHaveAttribute('data-copied', 'true');
  await expect(page.locator('[data-task-key="collect"]')).not.toHaveAttribute('data-copied', 'true');
  // Every request the dialog sent carried the same, non-empty key and body.
  expect(posts.length).toBeGreaterThanOrEqual(1);
  const sent = posts[0] ?? { key: '', body: '' };
  expect(sent.key.length).toBeGreaterThan(0);
  expect(posts.every((p) => p.key === sent.key && p.body === sent.body)).toBe(true);
  // The same request again, on purpose: the duplicate answer names the run already made.
  const again = await page.request.post(`/api/runs/${runId}/rerun`, {
    headers: { Authorization: `Bearer ${API_TOKEN}`, 'Idempotency-Key': sent.key, 'Content-Type': 'application/json' },
    data: sent.body,
  });
  expect(again.status()).toBe(200);
  const duplicate = (await again.json()) as { duplicate: boolean; run: { id: string } };
  expect(duplicate.duplicate).toBe(true);
  expect(duplicate.run.id).toBe(newRunId);

  // Exactly one re-run of the source exists.
  const reruns = await page.request.get(`/api/runs?rerunOf=${runId}`, { headers: { Authorization: `Bearer ${API_TOKEN}` } });
  expect(reruns.ok()).toBe(true);
  const body = (await reruns.json()) as { items: { id: string }[]; total: number };
  expect(body.items.map((r) => r.id)).toEqual([newRunId]);
});

test('replay of a running run stays at live and reaches the final state without a reload', async ({ page }) => {
  await registerAndStart(page, chain(`e2e-replay-live-${Date.now().toString(36)}`));
  await page.evaluate(() => {
    (window as Window & { __sameDocument?: boolean }).__sameDocument = true;
  });
  await page.getByTestId('mode-replay').click();
  await expect(slider(page)).toBeVisible({ timeout: 15_000 });
  await expect(page.getByTestId('replay-at-live')).toBeVisible();
  await expect(page.getByTestId('replay-run-state')).toHaveAttribute('data-state', 'SUCCEEDED', { timeout: 60_000 });
  expect(await position(page)).toBe(Number(await slider(page).getAttribute('aria-valuemax')));
  await expect(page.locator('[data-task-key="third"]')).toHaveAttribute('data-state', 'SUCCEEDED');
  expect(await page.evaluate(() => (window as Window & { __sameDocument?: boolean }).__sameDocument)).toBe(true);
});
