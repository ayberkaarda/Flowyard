import { expect, test, type Page } from '@playwright/test';
import { signInAndOpen } from './signIn';

/**
 * The etl-15 example with its random failures replaced by plain sleeps, so the run is
 * deterministic: every task must succeed on its first attempt.
 */
function deterministicEtl(name: string) {
  const sleep = (millis: number) => ({ handler: 'sleep', input: { millis } });
  return {
    name,
    tasks: [
      { key: 'extract-orders', handler: 'http.call', input: { method: 'GET', url: 'http://api:8080/actuator/health' }, maxAttempts: 5 },
      { key: 'extract-customers', ...sleep(400) },
      { key: 'extract-products', ...sleep(300) },
      { key: 'validate-orders', handler: 'echo', dependsOn: ['extract-orders'], input: { message: 'orders schema ok' } },
      { key: 'validate-customers', handler: 'echo', dependsOn: ['extract-customers'], input: { message: 'customers schema ok' } },
      { key: 'validate-products', handler: 'echo', dependsOn: ['extract-products'], input: { message: 'products schema ok' } },
      { key: 'clean-orders', dependsOn: ['validate-orders'], ...sleep(250) },
      { key: 'dedupe-customers', dependsOn: ['validate-customers'], ...sleep(300), maxAttempts: 4 },
      { key: 'join-orders-customers', dependsOn: ['clean-orders', 'dedupe-customers'], ...sleep(500) },
      { key: 'enrich-products', dependsOn: ['validate-products', 'join-orders-customers'], ...sleep(300) },
      { key: 'aggregate-daily', dependsOn: ['join-orders-customers', 'enrich-products'], ...sleep(350) },
      { key: 'aggregate-by-region', dependsOn: ['join-orders-customers'], ...sleep(350) },
      { key: 'load-warehouse', dependsOn: ['aggregate-daily', 'aggregate-by-region'], ...sleep(300), idempotencyKey: '{workflow}:{runId}:{taskKey}' },
      { key: 'refresh-dashboard', dependsOn: ['load-warehouse'], ...sleep(200) },
      { key: 'notify', handler: 'echo', dependsOn: ['refresh-dashboard'], input: { message: 'nightly ETL finished' } },
    ],
  };
}

interface Received {
  runId: string;
  taskKey: string;
  state: string;
  ts: string;
  receivedAt: number;
}

declare global {
  interface Window {
    __receivedStateChanges?: Received[];
  }
}

/** Records the browser's receive time of every task.state_changed, before the app handles it. */
async function recordStateChanges(page: Page) {
  await page.addInitScript(() => {
    const Native = window.EventSource;
    const received: Received[] = [];
    window.__receivedStateChanges = received;
    window.EventSource = class extends Native {
      constructor(url: string | URL, init?: EventSourceInit) {
        super(url, init);
        this.addEventListener('task.state_changed', (event: MessageEvent<string>) => {
          const receivedAt = Date.now();
          try {
            const data = JSON.parse(event.data) as Omit<Received, 'receivedAt'>;
            received.push({ runId: data.runId, taskKey: data.taskKey, state: data.state, ts: data.ts, receivedAt });
          } catch {
            // Not ours to judge here; the app ignores malformed events too.
          }
        });
      }
    };
  });
}

function percentile(sorted: number[], p: number): number {
  if (sorted.length === 0) return NaN;
  const index = Math.min(sorted.length - 1, Math.ceil((p / 100) * sorted.length) - 1);
  return sorted[Math.max(0, index)] ?? NaN;
}

test('a registered workflow runs to success and the graph follows it live', async ({ page }) => {
  await recordStateChanges(page);
  const name = `e2e-etl-${Date.now().toString(36)}`;
  const definition = deterministicEtl(name);

  // Sign in and register through the form, exactly as an operator would.
  await signInAndOpen(page, '/workflows/new');
  await page.getByRole('textbox', { name: 'Definition JSON' }).fill(JSON.stringify(definition, null, 2));
  await page.getByRole('button', { name: 'Register', exact: true }).click();
  await expect(page).toHaveURL(new RegExp(`/workflows/${name}$`));
  await expect(page.getByRole('heading', { level: 2, name })).toBeVisible();
  await expect(page.getByText('Live', { exact: true })).toBeVisible();

  // Start it from the workflow page and land on the run.
  await page.getByRole('button', { name: 'Start a run' }).click();
  await expect(page).toHaveURL(/\/runs\/[0-9a-f-]{36}/);
  const runId = /\/runs\/([0-9a-f-]{36})/.exec(page.url())?.[1] ?? '';
  expect(runId).not.toBe('');

  const nodes = page.locator('[data-task-key]');
  await expect(nodes).toHaveCount(definition.tasks.length);
  await expect(page.locator('[data-task-key][data-state="SUCCEEDED"]')).toHaveCount(definition.tasks.length, { timeout: 60_000 });
  for (const task of definition.tasks) {
    await expect(page.locator(`[data-task-key="${task.key}"]`)).toHaveAttribute('data-state', 'SUCCEEDED');
  }
  await expect(page.getByTestId('stat-done')).toContainText(`${definition.tasks.length}/${definition.tasks.length}`);
  await expect(page.getByText('Succeeded', { exact: true }).first()).toBeVisible();

  // Latency: database clock at the change versus the browser's clock on arrival.
  const received = (await page.evaluate(() => window.__receivedStateChanges ?? [])).filter((e) => e.runId === runId);
  const latencies = received.map((e) => e.receivedAt - Date.parse(e.ts)).sort((a, b) => a - b);
  const p50 = percentile(latencies, 50);
  const p95 = percentile(latencies, 95);
  const max = latencies[latencies.length - 1] ?? NaN;
  const succeeded = new Set(received.filter((e) => e.state === 'SUCCEEDED').map((e) => e.taskKey));
  console.log(
    `task.state_changed latency over ${latencies.length} events (${succeeded.size} SUCCEEDED live): ` +
      `min ${latencies[0] ?? NaN} ms, p50 ${p50} ms, p95 ${p95} ms, max ${max} ms`,
  );
  expect(latencies.length).toBeGreaterThanOrEqual(15);
  expect(p95).toBeLessThan(300);
});

test('a definition with a cycle is rejected with its path', async ({ page }) => {
  const name = `e2e-cycle-${Date.now().toString(36)}`;
  await signInAndOpen(page, '/workflows/new');
  await page.getByRole('textbox', { name: 'Definition JSON' }).fill(
    JSON.stringify({
      name,
      tasks: [
        { key: 'a', handler: 'echo', dependsOn: ['c'] },
        { key: 'b', handler: 'echo', dependsOn: ['a'] },
        { key: 'c', handler: 'echo', dependsOn: ['b'] },
      ],
    }),
  );
  await page.getByRole('button', { name: 'Register', exact: true }).click();
  const result = page.getByRole('alert').filter({ hasText: 'Rejected' });
  await expect(result.getByRole('heading', { name: 'This definition has a cycle.' })).toBeVisible();
  await expect(result.getByTestId('violation').first()).toContainText('CYCLE');
  await expect(result.getByTestId('violation').first()).toContainText('->');
  await expect(result.getByText(/400 · application\/problem\+json/)).toBeVisible();
});
