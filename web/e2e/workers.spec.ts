import { expect, test, type APIRequestContext } from '@playwright/test';
import { auth } from './cluster';
import { signInAndOpen } from './signIn';

/**
 * The Workers view against the compose stack (ADR 0012, "Worker registry"). Workers of any age may run there: one that
 * reports itself is listed as live, one that does not is absent while idle and unregistered while it holds a task. So
 * the first test takes the list as it is, an empty one included, and the second gives the workers something to hold.
 */

interface Listed {
  workerId: string;
  state: 'live' | 'lost' | 'ended' | 'unregistered';
  runningTasks: number | null;
}

const LABEL: Record<Listed['state'], string> = { live: 'Live', lost: 'Lost', ended: 'Ended', unregistered: 'Unregistered' };

async function readWorkers(request: APIRequestContext): Promise<Listed[]> {
  const answer = await request.get('/api/workers', { headers: auth });
  expect(answer.status(), await answer.text()).toBe(200);
  return ((await answer.json()) as { workers: Listed[] }).workers;
}

test('the Workers view opens from the navigation and agrees with the API, whatever is registered', async ({ page, request }) => {
  await signInAndOpen(page, '/runs');
  await page.getByRole('navigation', { name: 'Primary' }).getByRole('link', { name: 'Workers' }).click();
  await expect(page).toHaveURL(/\/workers$/);
  await expect(page.getByRole('heading', { level: 1, name: 'Workers' })).toBeVisible();
  await expect(page.getByTestId('workers-read')).toContainText('Read');

  // The page reads every 5 s and workers come and go: compare until both saw the same.
  await expect(async () => {
    const workers = await readWorkers(request);
    const live = workers.filter((w) => w.state === 'live').length;
    await expect(page.getByTestId('stat-live')).toContainText(`${String(live)}live worker`, { timeout: 6_000 });
    if (workers.length === 0) {
      await expect(page.getByRole('heading', { name: 'No workers yet.' })).toBeVisible({ timeout: 1_000 });
    } else {
      await expect(page.getByTestId('slots-headline')).toBeVisible({ timeout: 1_000 });
      await expect(page.getByRole('button', { name: `All, ${String(workers.length)}` })).toBeVisible({ timeout: 1_000 });
    }
  }).toPass({ timeout: 60_000 });
});

test('a worker that holds a task is listed, and the run shows how it is connected', async ({ page, request }) => {
  const workflow = `e2e-workers-${Math.random().toString(36).slice(2, 8)}`;
  const registered = await request.post('/api/workflows', {
    headers: auth,
    data: { name: workflow, tasks: [{ key: 'hold', handler: 'sleep', input: { millis: 90_000 }, maxAttempts: 1 }] },
  });
  expect(registered.status(), await registered.text()).toBe(201);
  const started = await request.post(`/api/workflows/${workflow}/runs`, { headers: auth, data: {} });
  expect(started.status(), await started.text()).toBe(201);
  const runId = ((await started.json()) as { id: string }).id;

  try {
    let holder = '';
    await expect
      .poll(
        async () => {
          const run = (await (await request.get(`/api/runs/${runId}`, { headers: auth })).json()) as { tasks: { state: string; workerId: string | null }[] };
          const task = run.tasks.find((t) => t.state === 'RUNNING');
          holder = task?.workerId ?? '';
          return holder;
        },
        { timeout: 60_000 },
      )
      .not.toBe('');

    await signInAndOpen(page, `/workers?worker=${encodeURIComponent(holder)}`);
    const row = page.locator(`tr[data-worker-id="${holder}"]`).first();
    await expect(row).toBeVisible({ timeout: 30_000 });
    const listed = (await readWorkers(request)).find((w) => w.workerId === holder);
    expect(listed?.state).toMatch(/^(live|unregistered)$/);
    await expect(row).toContainText(LABEL[listed?.state ?? 'live']);
    await expect(page.getByTestId('slots-headline')).not.toHaveText('No registered worker is live.');
    await expect(page.getByRole('searchbox', { name: 'Find a worker by id' })).toHaveValue(holder);

    // The connection follows from the id alone, so the label is there for a worker that never reported.
    await page.getByRole('navigation', { name: 'Primary' }).getByRole('link', { name: 'Runs' }).click();
    await page.getByRole('link', { name: `Open run ${runId.replace(/-/g, '').slice(0, 6)} of ${workflow}` }).click();
    const inspector = page.getByTestId('inspector');
    const connection = holder.includes(':') ? 'Remote' : 'Java';
    await expect(inspector.getByText(new RegExp(`on ${holder.replace(/[^\w:-]/g, '.')} ${connection}`))).toBeVisible();
    await expect(page.getByTestId('stat-workers')).toContainText(connection === 'Remote' ? 'remote worker involved' : 'worker involved');
  } finally {
    await request.post(`/api/runs/${runId}/cancel`, { headers: auth });
  }
});
