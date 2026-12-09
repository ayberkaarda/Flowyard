import { createHmac } from 'node:crypto';
import { expect, test, type APIRequestContext } from '@playwright/test';
import { auth } from './cluster';
import { signInAndOpen } from './signIn';

/**
 * Triggers end to end, against the compose stack started with FLOWYARD_TRIGGERS_SECRET_KEY set:
 * a webhook created in the form, signed and sent through the proxy, its firing arriving live; a
 * replay answered as a duplicate; the proxy's exact-path check; Fire now on a paused schedule; and
 * a pause made elsewhere showing up in the list.
 */

const suffix = () => Math.random().toString(36).slice(2, 8);

async function registerWorkflow(request: APIRequestContext, name: string) {
  const answer = await request.post('/api/workflows', {
    headers: auth,
    data: { name, tasks: [{ key: 'hello', handler: 'echo', input: { message: 'started by a trigger' } }] },
  });
  expect(answer.ok(), await answer.text()).toBeTruthy();
}

function sign(secret: string, timestamp: string, body: string): string {
  return createHmac('sha256', secret).update(`${timestamp}.${body}`).digest('hex');
}

async function sendHook(request: APIRequestContext, path: string, secret: string, timestamp: string, body: string) {
  return request.post(path, {
    headers: {
      'Content-Type': 'application/json',
      'X-Flowyard-Timestamp': timestamp,
      'X-Flowyard-Signature': `v1=${sign(secret, timestamp, body)}`,
    },
    data: body,
  });
}

async function deleteTrigger(request: APIRequestContext, id: string | null) {
  if (id) await request.delete(`/api/triggers/${id}`, { headers: auth });
}

test('a webhook made in the form fires once per signed request and its run succeeds live', async ({ page, request }) => {
  const workflow = `hooked-${suffix()}`;
  const name = `e2e-hook-${suffix()}`;
  await registerWorkflow(request, workflow);
  let id: string | null = null;
  try {
    await signInAndOpen(page, '/triggers/new');
    await page.getByRole('radio', { name: /Webhook/ }).check();
    await page.getByLabel('Name').fill(name);
    await page.getByLabel('Workflow').selectOption(workflow);
    await page.getByLabel('Body goes to param').fill('payload');
    await page.getByRole('button', { name: 'Add mapping' }).click();
    await page.getByLabel('Param 1').fill('ref');
    await page.getByLabel('Pointer 1').fill('/ref');
    await page.getByRole('button', { name: 'Create trigger' }).click();

    // The secret, once.
    const dialog = page.getByTestId('secret-dialog');
    await expect(dialog).toBeVisible();
    const secret = (await dialog.getByTestId('secret-value').textContent())?.trim() ?? '';
    expect(secret).toMatch(/^fys_[A-Za-z0-9_-]{43}$/);
    await dialog.getByLabel("I've stored the secret").check();
    await dialog.getByRole('button', { name: 'Open the trigger' }).click();
    await expect(page).toHaveURL(/\/triggers\/[0-9a-f-]{36}$/);
    id = page.url().split('/').pop() ?? null;
    await expect(page.getByRole('heading', { level: 1, name })).toBeVisible();
    await expect(page.locator('body')).not.toContainText(secret);
    await expect(page.getByTestId('webhook-url')).toHaveText(new RegExp(`/api/hooks/${id ?? ''}$`));

    // Signed in the test, sent through the proxy, while the page watches.
    const body = JSON.stringify({ ref: 'refs/heads/main', head_commit: { id: 'abc123' } });
    const timestamp = String(Math.floor(Date.now() / 1000));
    const first = await sendHook(request, `/api/hooks/${id ?? ''}`, secret, timestamp, body);
    expect(first.status(), await first.text()).toBe(202);
    const accepted = (await first.json()) as { firingId: number; runId: string; outcome: string; duplicate: boolean };
    expect(accepted).toMatchObject({ outcome: 'STARTED', duplicate: false });

    const rows = page.getByTestId('firing-row');
    await expect(rows).toHaveCount(1);
    const row = rows.first();
    await expect(row).toHaveAttribute('data-firing-id', String(accepted.firingId));
    await expect(row).toContainText('Webhook');
    await expect(row).toContainText('Started');
    await expect(row.getByRole('link', { name: accepted.runId.replace(/-/g, '').slice(0, 6) })).toBeVisible();
    await expect(row).toContainText('Succeeded', { timeout: 60_000 });

    // The same request again: the first result, no second firing.
    const replay = await sendHook(request, `/api/hooks/${id ?? ''}`, secret, timestamp, body);
    expect(replay.status()).toBe(200);
    expect(await replay.json()).toMatchObject({ firingId: accepted.firingId, runId: accepted.runId, duplicate: true });
    await page.waitForTimeout(1500);
    await expect(rows).toHaveCount(1);

    // The run knows who started it.
    await row.getByRole('link', { name: accepted.runId.replace(/-/g, '').slice(0, 6) }).click();
    await expect(page.getByTestId('started-by')).toContainText(`Started by ${name} · Webhook`);

    // Only the exact lowercase path passes the proxy.
    const upper = await sendHook(request, `/api/hooks/${(id ?? '').toUpperCase()}`, secret, timestamp, body);
    expect(upper.status()).toBe(404);
    const slash = await sendHook(request, `/api/hooks/${id ?? ''}/`, secret, timestamp, body);
    expect(slash.status()).toBe(404);
  } finally {
    await deleteTrigger(request, id);
  }
});

test('Fire now starts a run of a paused schedule, and a pause elsewhere reaches the list live', async ({ page, request }) => {
  const workflow = `scheduled-${suffix()}`;
  await registerWorkflow(request, workflow);
  const created: string[] = [];
  try {
    const make = async (name: string, enabled: boolean) => {
      const answer = await request.post('/api/triggers', {
        headers: auth,
        data: {
          name,
          kind: 'CRON',
          enabled,
          description: null,
          workflow: { name: workflow, version: null },
          params: {},
          cron: { expression: '0 0 1 1 *', timezone: 'UTC', missedRunPolicy: 'RUN_ONCE', catchUpLimit: 10 },
        },
      });
      expect(answer.status(), await answer.text()).toBe(201);
      const id = ((await answer.json()) as { id: string }).id;
      created.push(id);
      return id;
    };
    const pausedName = `e2e-paused-${suffix()}`;
    const liveName = `e2e-yearly-${suffix()}`;
    const pausedId = await make(pausedName, false);
    const liveId = await make(liveName, true);

    // Fire now on the paused one.
    await signInAndOpen(page, `/triggers/${pausedId}`);
    await expect(page.getByTestId('paused-chip')).toBeVisible();
    await page.getByRole('button', { name: 'Fire now (paused)' }).click();
    const panel = page.getByTestId('fire-now-panel');
    await panel.getByRole('button', { name: 'Fire now (paused)' }).click();
    await expect(panel.getByTestId('fire-result')).toContainText('Started run');
    const row = page.getByTestId('firing-row').first();
    await expect(row).toHaveAttribute('data-source', 'MANUAL');
    await expect(row).toContainText('Succeeded', { timeout: 60_000 });
    // Still paused afterwards.
    await expect(page.getByTestId('paused-chip')).toBeVisible();

    // The list, then a pause made through the API.
    await page.getByRole('link', { name: 'Triggers' }).first().click();
    const live = page.locator(`[data-trigger-id="${liveId}"]`);
    await expect(live.getByRole('switch')).toHaveAttribute('aria-checked', 'true');
    const pause = await request.post(`/api/triggers/${liveId}/pause`, { headers: auth });
    expect(pause.status()).toBe(200);
    await expect(live.getByRole('switch')).toHaveAttribute('aria-checked', 'false');
    await expect(live).toContainText('Paused');

    // And back from the switch itself.
    await live.getByRole('switch').click();
    await expect(live.getByRole('switch')).toHaveAttribute('aria-checked', 'true');
    await expect(live.getByTestId('next-fire')).toContainText('in ');
  } finally {
    for (const id of created) await deleteTrigger(request, id);
  }
});
