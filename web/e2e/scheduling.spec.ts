import { expect, test, type APIRequestContext } from '@playwright/test';
import { auth } from './cluster';
import { signInAndOpen } from './signIn';

/**
 * Fair scheduling end to end (ADR 0010, test 22), against the compose stack: two tenants under
 * load on the Scheduling page, a weight edited in the table, the runs list filtered by tenant, and
 * a run started from the panel with a tenant and priority, its badges linking back to Scheduling.
 */

const suffix = () => Math.random().toString(36).slice(2, 8);

/** Enough long sleeps that both tenants stay busy (running or waiting) while the test looks. */
function busyWorkflow(name: string) {
  return {
    name,
    tasks: Array.from({ length: 24 }, (_, i) => ({ key: `sleep-${String(i)}`, handler: 'sleep', input: { millis: 90_000 }, maxAttempts: 1 })),
  };
}

async function startRun(request: APIRequestContext, workflow: string, body: Record<string, unknown>): Promise<string> {
  const answer = await request.post(`/api/workflows/${workflow}/runs`, { headers: auth, data: body });
  expect(answer.status(), await answer.text()).toBe(201);
  return ((await answer.json()) as { id: string }).id;
}

test('two tenants share the pool on the Scheduling page, a weight edit takes effect, and runs carry their tenant', async ({ page, request }) => {
  const sfx = suffix();
  const workflow = `e2e-sched-${sfx}`;
  const a = `e2e-a-${sfx}`;
  const b = `e2e-b-${sfx}`;
  const c = `e2e-c-${sfx}`;
  const runs: string[] = [];

  const registered = await request.post('/api/workflows', { headers: auth, data: busyWorkflow(workflow) });
  expect(registered.status(), await registered.text()).toBe(201);
  try {
    runs.push(await startRun(request, workflow, { tenant: a }));
    runs.push(await startRun(request, workflow, { tenant: b, priority: 7 }));

    // Both tenants show up once the leader samples them (every 5 s).
    await signInAndOpen(page, `/scheduling?tenant=${a}`);
    await expect(page.getByRole('banner').getByText('Live', { exact: true })).toBeVisible();
    const table = page.getByRole('region', { name: 'Tenants' });
    const rowA = table.locator(`tr[data-tenant="${a}"]`);
    const rowB = table.locator(`tr[data-tenant="${b}"]`);
    await expect(rowA).toBeVisible({ timeout: 30_000 });
    await expect(rowB).toBeVisible();
    await expect(rowA).toHaveAttribute('aria-current', 'true');
    await expect(page.getByTestId('sampled')).toContainText('Sampled');
    await expect(page.getByTestId('fairness-chart')).toBeVisible();
    await expect(page.getByRole('region', { name: `Priorities of ${a}` })).toBeVisible();
    await expect(page.getByRole('region', { name: `Runs of ${a}` }).getByRole('link', { name: runs[0]?.replace(/-/g, '').slice(0, 6) ?? '' })).toBeVisible();

    // A weight edit shows in the table at once and is stored.
    await rowA.getByRole('button', { name: `Weight of ${a}: 1, edit` }).click();
    const input = rowA.getByRole('textbox', { name: `Weight of ${a}` });
    await input.fill('140');
    await expect(rowA.getByRole('alert')).toHaveText('A weight is a whole number from 1 to 100.');
    await expect(rowA.getByRole('button', { name: 'Save' })).toBeDisabled();
    await input.fill('3');
    await rowA.getByRole('button', { name: 'Save' }).click();
    await expect(rowA.getByRole('button', { name: `Weight of ${a}: 3, edit` })).toBeVisible();
    const weights = (await (await request.get('/api/scheduling/tenants', { headers: auth })).json()) as { items: { tenant: string; weight: number }[] };
    expect(weights.items.find((w) => w.tenant === a)?.weight).toBe(3);
    // The next samples keep it.
    await page.waitForTimeout(6_000);
    await expect(rowA.getByRole('button', { name: `Weight of ${a}: 3, edit` })).toBeVisible();

    // The runs list filters by tenant, and every row shows its tenant and priority.
    await page.getByRole('navigation', { name: 'Primary' }).getByRole('link', { name: 'Runs' }).click();
    await page.getByRole('combobox', { name: 'Tenant' }).selectOption(b);
    await expect(page).toHaveURL(new RegExp(`/runs\\?tenant=${b}$`));
    const list = page.getByRole('region', { name: 'Runs' });
    await expect(list.locator('tr[data-run-id]')).toHaveCount(1);
    const rowRunB = list.locator(`tr[data-run-id="${runs[1] ?? ''}"]`);
    await expect(rowRunB.getByRole('link', { name: `Tenant ${b}, open Scheduling` })).toBeVisible();
    await expect(rowRunB.getByLabel('Priority 7')).toBeVisible();

    // The start panel sends tenant and priority and says what priority does.
    await page.getByRole('button', { name: 'Clear' }).click();
    await page.getByRole('button', { name: 'Start a run' }).click();
    const panel = page.getByRole('region', { name: 'Start a run' });
    await panel.getByLabel('Workflow').selectOption(workflow);
    await expect(panel.getByLabel(/^Tenant/)).toHaveAttribute('placeholder', workflow);
    await expect(panel.getByTestId('within-tenant-note')).toContainText(`Priority orders runs within tenant ${workflow} only.`);
    await panel.getByLabel(/^Tenant/).fill(c);
    await panel.getByLabel('Priority', { exact: true }).selectOption('9');
    await expect(panel.getByTestId('within-tenant-note')).toContainText(`Priority 9 orders runs within tenant ${c} only.`);
    await expect(panel.getByTestId('scheduling-resolved')).toContainText('new tenant, weight 1');
    const created = page.waitForResponse((r) => r.request().method() === 'POST' && r.url().endsWith(`/api/workflows/${workflow}/runs`));
    await panel.getByRole('button', { name: 'Start run' }).click();
    const sent = (await created).request().postDataJSON() as { tenant?: string; priority?: number };
    expect(sent).toMatchObject({ tenant: c, priority: 9 });
    await expect(page).toHaveURL(/\/runs\/[0-9a-f-]{36}$/);
    const runC = /\/runs\/([0-9a-f-]{36})/.exec(page.url())?.[1] ?? '';
    runs.push(runC);
    const detail = (await (await request.get(`/api/runs/${runC}`, { headers: auth })).json()) as { tenant: string; priority: number };
    expect(detail).toMatchObject({ tenant: c, priority: 9 });

    // The run header badges; the tenant opens Scheduling filtered to it.
    await expect(page.getByLabel('Priority 9')).toBeVisible();
    await page.getByRole('link', { name: `Tenant ${c}, open Scheduling` }).click();
    await expect(page).toHaveURL(new RegExp(`/scheduling\\?tenant=${c}$`));
    await expect(page.getByRole('heading', { level: 1, name: 'Scheduling' })).toBeVisible();
  } finally {
    for (const id of runs) await request.post(`/api/runs/${id}/cancel`, { headers: auth });
    for (const t of [a, b, c]) await request.delete(`/api/scheduling/tenants/${t}`, { headers: auth });
  }
});
