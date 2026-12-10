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

const SECRET_SHAPE = /^fys_[A-Za-z0-9_-]{43}$/;

// A real webhook secret is on screen in this file: nothing may keep a picture or a trace of it.
// (These options force a worker of their own, so they apply to the whole file.)
test.use({ trace: 'off', screenshot: 'off', video: 'off' });

test.describe('webhook triggers', () => {
  // Without operator auth and FLOWYARD_TRIGGERS_SECRET_KEY the stack has webhooks off: say so at once.
  test.beforeAll(async ({ request }) => {
    const answer = await request.get('/api/triggers', { headers: auth });
    expect(answer.status(), 'GET /api/triggers').toBe(200);
    const { webhooksAvailable } = (await answer.json()) as { webhooksAvailable?: boolean };
    expect(
      webhooksAvailable,
      'webhooks are off on this stack: start it with FLOWYARD_TRIGGERS_SECRET_KEY set (32 random bytes, base64) and operator auth enforced',
    ).toBe(true);
  });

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

      // The secret, once. Read it, then blank it in the DOM at once, so no failure snapshot can
      // carry it; matchers only ever see booleans about it.
      const dialog = page.getByTestId('secret-dialog');
      await expect(dialog).toBeVisible();
      const value = dialog.getByTestId('secret-value');
      const secret = ((await value.textContent()) ?? '').trim();
      await value.evaluate((el) => {
        el.textContent = 'fys_...(redacted by the test)';
      });
      expect(SECRET_SHAPE.test(secret), 'the secret has the documented shape').toBe(true);
      await dialog.getByLabel("I've stored the secret").check();
      await dialog.getByRole('button', { name: 'Open the trigger' }).click();
      await expect(page).toHaveURL(/\/triggers\/[0-9a-f-]{36}$/);
      id = page.url().split('/').pop() ?? null;
      const hookPath = `/api/hooks/${id ?? ''}`;
      await expect(page.getByRole('heading', { level: 1, name })).toBeVisible();
      const shown = (await page.locator('body').textContent()) ?? '';
      expect(shown.includes(secret), 'the secret is not on the trigger page').toBe(false);
      await expect(page.getByTestId('webhook-url')).toHaveText(new RegExp(`${hookPath}$`));

      // A live stream and a loaded, empty history first; from here on the history is not read
      // again, so the row can only come from trigger.fired.
      await expect(page.getByRole('banner').getByText('Live', { exact: true })).toBeVisible();
      await expect(page.getByText('No request has started a run yet.')).toBeVisible();
      let historyReads = 0;
      page.on('request', (r) => {
        if (r.method() === 'GET' && /\/api\/triggers\/[^/]+\/firings/.test(r.url())) historyReads++;
      });

      // Signed in the test, sent through the proxy, while the page watches.
      const body = JSON.stringify({ ref: 'refs/heads/main', head_commit: { id: 'abc123' } });
      const timestamp = String(Math.floor(Date.now() / 1000));
      const first = await sendHook(request, hookPath, secret, timestamp, body);
      expect(first.status(), await first.text()).toBe(202);
      const accepted = (await first.json()) as { firingId: number; runId: string; outcome: string; duplicate: boolean };
      expect(accepted).toMatchObject({ outcome: 'STARTED', duplicate: false });

      const rows = page.getByTestId('firing-row');
      await expect(rows).toHaveCount(1);
      const row = rows.first();
      await expect(row).toHaveAttribute('data-firing-id', String(accepted.firingId));
      expect(historyReads, 'the row came from the stream, not a history read').toBe(0);
      await expect(row).toContainText('Webhook');
      await expect(row).toContainText('Started');
      const runLink = row.getByRole('link', { name: accepted.runId.replace(/-/g, '').slice(0, 6) });
      await expect(runLink).toBeVisible();
      await expect(row).toContainText('Succeeded', { timeout: 60_000 });

      // The same request again: the first result, and the stored history holds exactly one firing.
      const replay = await sendHook(request, hookPath, secret, timestamp, body);
      expect(replay.status()).toBe(200);
      expect(await replay.json()).toMatchObject({ firingId: accepted.firingId, runId: accepted.runId, duplicate: true });
      const stored = await request.get(`/api/triggers/${id ?? ''}/firings?limit=200`, { headers: auth });
      expect(stored.status()).toBe(200);
      const storedIds = ((await stored.json()) as { items: { id: number }[] }).items.map((f) => f.id);
      expect(storedIds).toEqual([accepted.firingId]);
      await expect(rows).toHaveCount(1);

      // The run knows who started it.
      await runLink.click();
      await expect(page.getByTestId('started-by')).toContainText(`Started by ${name} · Webhook`);

      // Only the exact lowercase path passes, and the proxy itself refuses the rest: its own 404
      // page, not the API's problem+json answer from upstream.
      for (const path of [`/api/hooks/${(id ?? '').toUpperCase()}`, `${hookPath}/`, `${hookPath};x=1`]) {
        const refused = await sendHook(request, path, secret, timestamp, body);
        expect(refused.status(), path).toBe(404);
        expect(refused.headers()['content-type'] ?? '', `${path} answered by the proxy`).not.toContain('json');
      }
    } finally {
      await deleteTrigger(request, id);
    }
  });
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
