import { expect, test } from '@playwright/test';
import { API_TOKEN, signInAndOpen } from './signIn';

/**
 * Chaos is off by default, so this runs only against a stack started with FLOWYARD_CHAOS_ENABLED=true and at
 * least two workers (see docs/chaos.md). It kills the worker of a long task from the run page and follows
 * the recovery on the timeline: lease runs out, the reaper reclaims the task, another worker finishes it.
 */
test.skip(process.env.FLOWYARD_CHAOS_ENABLED !== 'true', 'needs a stack started with FLOWYARD_CHAOS_ENABLED=true');

const auth = { Authorization: `Bearer ${API_TOKEN}` };

interface ApiTask {
  key: string;
  state: string;
  attempt: number;
  workerId: string | null;
}

test('a worker killed from the run page is replaced and the timeline shows the recovery', async ({ page, request }) => {
  // Up to one 30 s lease, one reaper pass and the task again: well past the default timeout.
  test.setTimeout(240_000);

  const status = (await (await request.get('/api/chaos', { headers: auth })).json()) as { enabled: boolean; workers: unknown[] };
  expect(status.enabled).toBe(true);
  expect(status.workers.length).toBeGreaterThanOrEqual(2);

  const name = `e2e-chaos-${Date.now().toString(36)}`;
  const definition = {
    name,
    tasks: [
      { key: 'warm-up', handler: 'echo', input: { message: 'starting' } },
      { key: 'long-sleep', handler: 'sleep', dependsOn: ['warm-up'], input: { millis: 15_000 }, maxAttempts: 3 },
      { key: 'report', handler: 'echo', dependsOn: ['long-sleep'], input: { message: 'recovered' } },
    ],
  };
  const registered = await request.post('/api/workflows', { data: definition, headers: auth });
  expect(registered.status()).toBe(201);

  await signInAndOpen(page, `/workflows/${name}`);
  await page.getByRole('button', { name: 'Start a run' }).click();
  await expect(page).toHaveURL(/\/runs\/[0-9a-f-]{36}/);
  const runId = /\/runs\/([0-9a-f-]{36})/.exec(page.url())?.[1] ?? '';
  await expect(page.getByRole('banner').getByText('Live', { exact: true })).toBeVisible();
  await expect(page.locator('[data-task-key="long-sleep"]')).toHaveAttribute('data-state', 'RUNNING', { timeout: 30_000 });

  // The menu starts on the worker that holds the running task.
  const run = (await (await request.get(`/api/runs/${runId}`, { headers: auth })).json()) as { tasks: ApiTask[] };
  const holder = run.tasks.find((t) => t.key === 'long-sleep')?.workerId ?? '';
  expect(holder).not.toBe('');
  const chaos = page.getByRole('region', { name: 'Chaos' });
  await expect(chaos.getByRole('combobox')).toHaveValue(holder);
  await expect(chaos.getByText(/Nothing injected yet/)).toBeVisible();

  // Nothing happens before the confirmation.
  await chaos.getByRole('button', { name: 'Kill worker' }).click();
  const dialog = page.getByRole('alertdialog', { name: `Kill ${holder}?` });
  await expect(dialog).toContainText('1 running task of this run (long-sleep)');
  await dialog.getByRole('button', { name: 'Kill worker' }).click();
  await expect(page.getByRole('status').filter({ hasText: `${holder} was told to halt.` })).toBeVisible();

  const timeline = chaos.getByRole('list', { name: 'Recovery timeline' });
  await expect(timeline.getByText('Worker killed')).toBeVisible();
  await expect(timeline.locator('[data-stop="lease"]')).toContainText(/Lease (runs|ran) out/);

  // The reaper takes the task back once the lease has run out, and another attempt starts.
  await expect(timeline.locator('[data-stop="reclaim"]')).toContainText('Reaper reclaimed it', { timeout: 60_000 });
  await expect(timeline.locator('[data-stop="lease"]')).toContainText('Lease ran out');
  await expect(timeline.locator('[data-stop="claim"]')).toContainText('attempt 2', { timeout: 30_000 });
  await expect(chaos.getByTestId('chaos-recovery')).toContainText('from kill to a new claim:');

  // And the run still finishes.
  await expect(page.locator('[data-task-key="long-sleep"]')).toHaveAttribute('data-state', 'SUCCEEDED', { timeout: 60_000 });
  await expect(timeline.locator('[data-stop="finish"]')).toContainText('Run succeeded', { timeout: 30_000 });
  for (const key of ['detect', 'reclaim-claim', 'recover', 'finish']) {
    await expect(chaos.getByTestId(`chaos-stat-${key}`).locator('dd')).not.toHaveText('waiting');
  }
  const detect = await chaos.getByTestId('chaos-stat-detect').locator('dd').innerText();
  console.log(`kill to reclaim: ${detect}; ${await chaos.getByTestId('chaos-recovery').innerText()}`);

  const done = (await (await request.get(`/api/runs/${runId}`, { headers: auth })).json()) as { state: string; tasks: ApiTask[] };
  expect(done.state).toBe('SUCCEEDED');
  expect(done.tasks.find((t) => t.key === 'long-sleep')?.attempt).toBe(2);
});
