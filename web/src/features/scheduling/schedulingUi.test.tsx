import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import type { ReactNode } from 'react';
import { RouterProvider, createMemoryRouter, useLocation } from 'react-router';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { schedulingKeys, type Overview } from '../../api/scheduling';
import { StartRunPanel } from '../../components/StartRunPanel';
import { clock } from '../../domain/format';
import { createDispatcher } from '../../events/dispatch';
import { parseEvent } from '../../events/eventTypes';
import { RunsPage } from '../../pages/RunsPage';
import { SchedulingPage } from '../../pages/SchedulingPage';
import { TriggerFormPage } from '../../pages/TriggerFormPage';
import { PriorityBadge, TenantLink } from './TenantBadge';

type Answer = { status: number; body?: unknown };
type Handler = (method: string, path: string, body: unknown) => Answer | Promise<Answer> | undefined;

function json(status: number, body?: unknown): Response {
  return new Response(body === undefined ? null : JSON.stringify(body), {
    status,
    headers: { 'Content-Type': status >= 400 ? 'application/problem+json' : 'application/json' },
  });
}

function stubApi(handler: Handler) {
  const calls: { method: string; path: string; body: unknown }[] = [];
  vi.stubGlobal(
    'fetch',
    vi.fn((input: RequestInfo | URL, init?: RequestInit) => {
      const url = new URL(typeof input === 'string' ? input : input instanceof URL ? input.href : input.url, 'http://localhost');
      const path = url.pathname.replace(/^\/api/, '') + url.search;
      const method = init?.method ?? 'GET';
      const body = typeof init?.body === 'string' ? (JSON.parse(init.body) as unknown) : undefined;
      calls.push({ method, path, body });
      const fallback: Answer = { status: 404, body: { detail: `no stub for ${method} ${path}` } };
      return Promise.resolve(handler(method, path, body) ?? fallback).then((answer) => json(answer.status, answer.body));
    }),
  );
  return calls;
}

function Where() {
  const location = useLocation();
  return <output data-testid="where">{location.pathname + location.search}</output>;
}

function renderAt(path: string, routes: { path: string; element: ReactNode }[]) {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false }, mutations: { retry: false } } });
  const router = createMemoryRouter(
    routes.map((r) => ({
      path: r.path,
      element: (
        <>
          {r.element}
          <Where />
        </>
      ),
    })),
    { initialEntries: [path] },
  );
  render(
    <QueryClientProvider client={client}>
      <RouterProvider router={router} />
    </QueryClientProvider>,
  );
  return { client, router };
}

interface RawTenant {
  tenant: string;
  weight: number;
  description: string | null;
  running: number;
  available: number;
  availableCapped: boolean;
  delayed: number;
  delayedCapped: boolean;
  oldestWaitMillis: number | null;
  fairSlots: number;
  fairShare: number;
  actualShare: number;
  lanes: { priority: number; available: number; capped: boolean }[];
}

const tenant = (over: Partial<RawTenant> & { tenant: string }): RawTenant => ({
  weight: 1,
  description: null,
  running: 0,
  available: 0,
  availableCapped: false,
  delayed: 0,
  delayedCapped: false,
  oldestWaitMillis: null,
  fairSlots: 0,
  fairShare: 0,
  actualShare: 0,
  lanes: [],
  ...over,
});

const OVERVIEW = {
  sampledAt: new Date().toISOString(),
  sampleAgeMillis: 3000,
  sampleIntervalMillis: 5000,
  readyCountCap: 10000,
  runningTotal: 64,
  tenants: [
    tenant({ tenant: 'etl', weight: 1, description: 'Nightly order backfill', running: 12, available: 10000, availableCapped: true, oldestWaitMillis: 3_000_000, fairSlots: 7.1, fairShare: 0.111, actualShare: 0.1875, lanes: [{ priority: 5, available: 10000, capped: true }] }),
    tenant({ tenant: 'billing', weight: 4, description: 'Invoice settlement', running: 28, available: 1860, oldestWaitMillis: 400, fairSlots: 28.4, fairShare: 0.444, actualShare: 0.4375, lanes: [{ priority: 9, available: 64, capped: false }, { priority: 5, available: 1676, capped: false }, { priority: 1, available: 120, capped: false }] }),
    tenant({ tenant: 'build', weight: 2, running: 14, available: 37, delayed: 12, oldestWaitMillis: 1800, fairSlots: 14.2, fairShare: 0.222, actualShare: 0.219, lanes: [{ priority: 5, available: 37, capped: false }] }),
    tenant({ tenant: 'crm-sync', running: 7, available: 412, oldestWaitMillis: 6500, fairSlots: 7.1, fairShare: 0.111, actualShare: 0.109, lanes: [{ priority: 5, available: 412, capped: false }] }),
    tenant({ tenant: 'report', running: 3, available: 140, oldestWaitMillis: 12_000, fairSlots: 7.1, fairShare: 0.111, actualShare: 0.047, lanes: [{ priority: 5, available: 140, capped: false }] }),
  ],
};

const NOW = Date.now();
const SAMPLES = {
  sampleIntervalMillis: 5000,
  minutes: 60,
  samples: [0, 1, 2, 3].map((k) => ({
    ts: new Date(NOW - (4 - k) * 5000).toISOString(),
    runningTotal: 64,
    tenants: OVERVIEW.tenants.map((t) => ({ tenant: t.tenant, weight: t.tenant === 'billing' && k < 2 ? 1 : t.weight, running: t.running, available: t.available, delayed: t.delayed, oldestWaitMillis: t.oldestWaitMillis })),
  })),
};

const WEIGHTS = {
  items: [
    { tenant: 'billing', weight: 4, description: 'Invoice settlement', createdAt: null, updatedAt: null },
    { tenant: 'ml-train', weight: 3, description: 'GPU batch jobs', createdAt: null, updatedAt: null },
  ],
};

const RUN = (over: Record<string, unknown>) => ({
  id: '91c3e0aa-0000-4000-8000-000000000001',
  workflowName: 'settle-invoices',
  workflowVersion: 7,
  state: 'RUNNING',
  createdAt: new Date(NOW - 60_000).toISOString(),
  finishedAt: null,
  taskCounts: { RUNNING: 4, READY: 60, SUCCEEDED: 2 },
  tenant: 'billing',
  priority: 9,
  ...over,
});

function schedulingApi(over: Partial<Record<'overview' | 'samples' | 'weights', Answer>> = {}): Handler {
  return (method, path) => {
    if (method === 'GET' && path === '/scheduling') return over.overview ?? { status: 200, body: OVERVIEW };
    if (method === 'GET' && path.startsWith('/scheduling/samples')) return over.samples ?? { status: 200, body: SAMPLES };
    if (method === 'GET' && path === '/scheduling/tenants') return over.weights ?? { status: 200, body: WEIGHTS };
    if (method === 'GET' && path.startsWith('/runs?')) return { status: 200, body: { items: [RUN({}), RUN({ id: '0d77a4aa-0000-4000-8000-000000000002', state: 'SUCCEEDED', priority: 5 })], page: 0, size: 50, total: 2 } };
    return undefined;
  };
}

const schedulingRoutes = [
  { path: '/scheduling', element: <SchedulingPage /> },
  { path: '/runs', element: <p>runs page</p> },
];

afterEach(() => {
  vi.unstubAllGlobals();
});

describe('the Scheduling page', () => {
  it('shows the figures, the chart, the tenants busiest first and the busiest tenant selected', async () => {
    const calls = stubApi(schedulingApi());
    renderAt('/scheduling', schedulingRoutes);
    const table = await screen.findByRole('region', { name: 'Tenants' });
    expect(screen.getByTestId('stat-running-total')).toHaveTextContent('64');
    expect(screen.getByTestId('stat-tenants')).toHaveTextContent('5');
    expect(screen.getByTestId('stat-waiting')).toHaveTextContent('1');
    expect(screen.getByTestId('sampled')).toHaveTextContent(/Sampled \d+ s ago/);

    const rows = within(table).getAllByRole('row').slice(1);
    expect(rows.map((r) => r.getAttribute('data-tenant'))).toEqual(['billing', 'build', 'etl', 'crm-sync', 'report', 'ml-train']);
    const etl = rows[2] as HTMLElement;
    expect(etl).toHaveTextContent('10,000+');
    expect(etl).toHaveTextContent('above its share');
    expect(within(rows[4] as HTMLElement).getByTestId('waiting')).toHaveTextContent('Waiting');
    expect(rows[1]).toHaveTextContent('retries in backoff');
    // billing's weight went from 1 to 4 inside the series.
    expect(rows[0]).toHaveTextContent(/was 1 until \d\d:\d\d/);
    // A stored weight without work: muted, no work, its weight can be removed.
    expect(rows[5]).toHaveTextContent('No work');
    expect(within(rows[5] as HTMLElement).getByRole('button', { name: 'Remove weight' })).toBeInTheDocument();

    // The busiest tenant is selected: highlighted, its lanes and open runs shown.
    expect(rows[0]).toHaveAttribute('aria-current', 'true');
    const lanes = screen.getByRole('region', { name: 'Priorities of billing' });
    expect(within(lanes).getAllByTestId('priority-lane').map((l) => l.textContent)).toEqual(['Priority 964', 'Priority 5 default1,676', 'Priority 1120']);
    expect(lanes).toHaveTextContent('It never moves billing ahead of another tenant.');
    const open = await screen.findByRole('region', { name: 'Runs of billing' });
    await waitFor(() => {
      expect(within(open).getAllByRole('row')).toHaveLength(2);
    });
    expect(open).toHaveTextContent('Priority 9');
    expect(calls.some((c) => c.path === '/runs?page=0&size=50&tenant=billing')).toBe(true);

    const chart = await screen.findByTestId('fairness-chart');
    expect(chart.querySelectorAll('[data-testid="fair-line"]').length).toBeGreaterThan(0);
    expect(screen.getByRole('group', { name: 'Tenant to compare with its fair share' })).toHaveTextContent('billing28 · fair 28.4');
    expect(screen.getByTestId('chart-headline')).toHaveTextContent(/billing's weight went from 1 to 4/);
  });

  it('reads the samples from the keyboard, one sample per arrow key', async () => {
    stubApi(schedulingApi());
    renderAt('/scheduling', schedulingRoutes);
    await screen.findByTestId('fairness-chart');
    const plot = screen.getByLabelText('Chart: use the arrow keys to read the samples');
    plot.focus();
    fireEvent.keyDown(plot, { key: 'ArrowLeft' });
    const at = (k: number) => clock(Date.parse(SAMPLES.samples[k]?.ts ?? ''));
    expect(screen.getByRole('status', { name: `Sample at ${at(2)}` })).toHaveTextContent('64 running');
    fireEvent.keyDown(plot, { key: 'ArrowLeft' });
    expect(screen.getByRole('status', { name: `Sample at ${at(1)}` })).toBeInTheDocument();
    fireEvent.keyDown(plot, { key: 'ArrowRight', shiftKey: true });
    expect(screen.getByRole('status', { name: `Sample at ${at(3)}` })).toBeInTheDocument();
    fireEvent.keyDown(plot, { key: 'Escape' });
    expect(screen.queryByRole('status', { name: /^Sample at/ })).toBeNull();
  });

  it('selects the tenant named in the address, and from the legend', async () => {
    stubApi(schedulingApi());
    renderAt('/scheduling?tenant=report', schedulingRoutes);
    await screen.findByRole('region', { name: 'Priorities of report' });
    expect(screen.getByTestId('chart-headline')).toHaveTextContent('report is waiting below its fair share.');
    const legend = await screen.findByRole('group', { name: 'Tenant to compare with its fair share' });
    fireEvent.click(within(legend).getByRole('button', { name: /^etl/ }));
    await screen.findByRole('region', { name: 'Priorities of etl' });
    expect(screen.getByTestId('where')).toHaveTextContent('/scheduling?tenant=etl');
    // The range is kept in the address beside the tenant.
    fireEvent.click(screen.getByRole('button', { name: '15 min' }));
    expect(screen.getByTestId('where')).toHaveTextContent('/scheduling?tenant=etl&range=15');
    expect(screen.getByRole('button', { name: '15 min' })).toHaveAttribute('aria-pressed', 'true');
    // Every row, named colour or not, can be selected with a button (keyboard reachable).
    const select = screen.getByRole('button', { name: 'Select crm-sync' });
    expect(select).toHaveAttribute('aria-pressed', 'false');
    fireEvent.click(select);
    await screen.findByRole('region', { name: 'Priorities of crm-sync' });
    expect(screen.getByRole('button', { name: 'Select crm-sync' })).toHaveAttribute('aria-pressed', 'true');
  });

  it("does not show the previous tenant's open runs while the next tenant's load", async () => {
    let answerEtl: (a: Answer) => void = () => undefined;
    const etlRuns = new Promise<Answer>((resolve) => {
      answerEtl = resolve;
    });
    stubApi((method, path, body) => (path === '/runs?page=0&size=50&tenant=etl' ? etlRuns : schedulingApi()(method, path, body)));
    renderAt('/scheduling', schedulingRoutes);
    const billing = await screen.findByRole('region', { name: 'Runs of billing' });
    await waitFor(() => {
      expect(billing).toHaveTextContent('settle-invoices');
    });
    fireEvent.click(within(screen.getByRole('group', { name: 'Tenant to compare with its fair share' })).getByRole('button', { name: /^etl/ }));
    const etl = await screen.findByRole('region', { name: 'Runs of etl' });
    expect(etl).not.toHaveTextContent('settle-invoices');
    expect(etl.querySelector('[aria-busy="true"]')).not.toBeNull();
    answerEtl({ status: 200, body: { items: [RUN({ id: 'eeee0000-0000-4000-8000-000000000003', workflowName: 'backfill', tenant: 'etl', priority: 5 })], page: 0, size: 50, total: 1 } });
    await waitFor(() => {
      expect(etl).toHaveTextContent('backfill');
    });
  });

  it('edits a weight in place, refusing what the API would refuse', async () => {
    let weight = 1;
    const calls = stubApi((method, path, body) => {
      if (method === 'PUT' && path === '/scheduling/tenants/crm-sync') {
        weight = (body as { weight: number }).weight;
        return { status: 200, body: { tenant: 'crm-sync', weight, description: null, createdAt: null, updatedAt: null } };
      }
      if (method === 'GET' && path === '/scheduling') {
        return { status: 200, body: { ...OVERVIEW, tenants: OVERVIEW.tenants.map((t) => (t.tenant === 'crm-sync' ? { ...t, weight } : t)) } };
      }
      return schedulingApi()(method, path, body);
    });
    renderAt('/scheduling', schedulingRoutes);
    fireEvent.click(await screen.findByRole('button', { name: 'Weight of crm-sync: 1, edit' }));
    const input = screen.getByRole('textbox', { name: 'Weight of crm-sync' });
    fireEvent.change(input, { target: { value: '140' } });
    expect(screen.getByRole('alert')).toHaveTextContent('A weight is a whole number from 1 to 100.');
    expect(screen.getByRole('button', { name: 'Save' })).toBeDisabled();
    fireEvent.change(input, { target: { value: '3' } });
    fireEvent.click(screen.getByRole('button', { name: 'Save' }));
    await screen.findByRole('button', { name: 'Weight of crm-sync: 3, edit' });
    expect(calls.find((c) => c.method === 'PUT')?.body).toEqual({ weight: 3 });
  });

  it('sets a weight for a tenant with no work yet', async () => {
    const calls = stubApi((method, path, body) => {
      if (method === 'PUT' && path === '/scheduling/tenants/ml-eval') return { status: 200, body: { tenant: 'ml-eval', weight: 2, description: null, createdAt: null, updatedAt: null } };
      return schedulingApi()(method, path, body);
    });
    renderAt('/scheduling', schedulingRoutes);
    fireEvent.click(await screen.findByRole('button', { name: 'Set a weight' }));
    const form = screen.getByRole('form', { name: 'Set a weight' });
    fireEvent.change(within(form).getByLabelText('Tenant'), { target: { value: '-nope' } });
    fireEvent.click(within(form).getByRole('button', { name: 'Save weight' }));
    expect(within(form).getByRole('alert')).toHaveTextContent('Letters, digits');
    fireEvent.change(within(form).getByLabelText('Tenant'), { target: { value: 'ml-eval' } });
    fireEvent.click(within(form).getByRole('button', { name: 'Save weight' }));
    await waitFor(() => {
      expect(screen.queryByRole('form', { name: 'Set a weight' })).toBeNull();
    });
    expect(calls.find((c) => c.method === 'PUT')).toMatchObject({ path: '/scheduling/tenants/ml-eval', body: { weight: 2 } });
  });

  it('starts from the stored weight and description of a known tenant, so a new weight keeps the description', async () => {
    const calls = stubApi((method, path, body) => {
      if (method === 'PUT' && path === '/scheduling/tenants/billing') return { status: 200, body: { tenant: 'billing', weight: 6, description: 'Invoice settlement', createdAt: null, updatedAt: null } };
      return schedulingApi()(method, path, body);
    });
    renderAt('/scheduling', schedulingRoutes);
    fireEvent.click(await screen.findByRole('button', { name: 'Set a weight' }));
    const form = screen.getByRole('form', { name: 'Set a weight' });
    fireEvent.change(within(form).getByLabelText('Tenant'), { target: { value: 'billing' } });
    await waitFor(() => {
      expect(within(form).getByLabelText(/Description/)).toHaveValue('Invoice settlement');
    });
    expect(within(form).getByLabelText('Weight')).toHaveValue('4');
    fireEvent.change(within(form).getByLabelText('Weight'), { target: { value: '6' } });
    fireEvent.click(within(form).getByRole('button', { name: 'Save weight' }));
    await waitFor(() => {
      expect(calls.find((c) => c.method === 'PUT')?.body).toEqual({ weight: 6, description: 'Invoice settlement' });
    });
  });

  it('applies a tenant.changed event at once, then reads the overview again', async () => {
    let reportWeight = 1;
    const calls = stubApi((method, path, body) => {
      if (method === 'GET' && path === '/scheduling') {
        return { status: 200, body: { ...OVERVIEW, tenants: OVERVIEW.tenants.map((t) => (t.tenant === 'report' ? { ...t, weight: reportWeight } : t)) } };
      }
      return schedulingApi()(method, path, body);
    });
    const { client } = renderAt('/scheduling', schedulingRoutes);
    await screen.findByRole('button', { name: 'Weight of report: 1, edit' });
    const reads = calls.filter((c) => c.path === '/scheduling').length;
    // Set elsewhere: the server has the new weight, the event says so.
    reportWeight = 6;
    const event = parseEvent('tenant.changed', JSON.stringify({ type: 'tenant.changed', tenant: 'report', weight: 6, change: 'created', ts: new Date().toISOString() }));
    expect(event).not.toBeNull();
    act(() => {
      if (event) createDispatcher(client).dispatch(event);
    });
    // In the cache before any request answers.
    expect(client.getQueryData<Overview>(schedulingKeys.overview)?.tenants.find((t) => t.tenant === 'report')?.weight).toBe(6);
    await waitFor(() => {
      expect(calls.filter((c) => c.path === '/scheduling').length).toBeGreaterThan(reads);
    });
    expect(await screen.findByRole('button', { name: 'Weight of report: 6, edit' })).toBeInTheDocument();
  });

  it('says when the sample is stale', async () => {
    stubApi(schedulingApi({ overview: { status: 200, body: { ...OVERVIEW, sampleAgeMillis: 130_000 } } }));
    renderAt('/scheduling', schedulingRoutes);
    expect(await screen.findByTestId('stale-banner')).toHaveTextContent('No leader is sampling right now.');
    expect(screen.getByTestId('sampled')).toHaveTextContent('Sampled 2 min 10 s ago');
  });

  it('shows the empty state with the weights that stay', async () => {
    stubApi(schedulingApi({ overview: { status: 200, body: { ...OVERVIEW, runningTotal: 0, tenants: [] } } }));
    renderAt('/scheduling', schedulingRoutes);
    const empty = await screen.findByRole('region', { name: 'Nothing to share' });
    expect(empty).toHaveTextContent('Nothing is waiting or running.');
    await waitFor(() => {
      expect(empty).toHaveTextContent('Weights you set stay: billing 4, ml-train 3.');
    });
  });

  it('keeps the table for a tenant whose only tasks wait out a retry backoff', async () => {
    const retrying = tenant({ tenant: 'retrying', delayed: 4 });
    stubApi(schedulingApi({ overview: { status: 200, body: { ...OVERVIEW, runningTotal: 0, tenants: [retrying] } } }));
    renderAt('/scheduling', schedulingRoutes);
    const table = await screen.findByRole('region', { name: 'Tenants' });
    const row = table.querySelector('tr[data-tenant="retrying"]');
    expect(row).toHaveTextContent('retries in backoff');
    expect(row).not.toHaveTextContent('No work');
    expect(screen.queryByRole('region', { name: 'Nothing to share' })).toBeNull();
    expect(screen.getByTestId('stat-tenants')).toHaveTextContent('1');
  });

  it('says when nothing was sampled yet', async () => {
    stubApi(schedulingApi({ overview: { status: 200, body: { ...OVERVIEW, sampledAt: null, sampleAgeMillis: null, runningTotal: 0, tenants: [] } } }));
    renderAt('/scheduling', schedulingRoutes);
    expect(await screen.findByRole('heading', { name: 'No sample yet.' })).toBeInTheDocument();
    expect(screen.getByTestId('sampled')).toHaveTextContent('No sample yet');
  });

  it('says when the overview did not load and offers to try again', async () => {
    stubApi(schedulingApi({ overview: { status: 500, body: { detail: 'boom' } } }));
    renderAt('/scheduling', schedulingRoutes);
    const alert = await screen.findByRole('alert', { name: "Scheduling didn't load" });
    expect(alert).toHaveTextContent('Claims on the workers are not affected.');
    expect(within(alert).getByRole('button', { name: 'Try again' })).toBeInTheDocument();
  });
});

describe('tenant and priority elsewhere', () => {
  it('lists runs with their tenant and priority and filters by tenant', async () => {
    const calls = stubApi((method, path) => {
      if (method === 'GET' && path.startsWith('/runs?')) return { status: 200, body: { items: [RUN({})], page: 0, size: 50, total: 1 } };
      if (method === 'GET' && path === '/workflows') return { status: 200, body: { items: [] } };
      return schedulingApi()(method, path, undefined);
    });
    renderAt('/runs?tenant=billing', [
      { path: '/runs', element: <RunsPage /> },
      { path: '/scheduling', element: <p>scheduling</p> },
    ]);
    const link = await screen.findByRole('link', { name: 'Tenant billing, open Scheduling' });
    expect(link).toHaveAttribute('href', '/scheduling?tenant=billing');
    expect(screen.getByLabelText('Priority 9')).toBeInTheDocument();
    expect(calls.some((c) => c.path === '/runs?page=0&size=50&tenant=billing')).toBe(true);
    const select = screen.getByRole('combobox', { name: 'Tenant' });
    await waitFor(() => {
      expect(within(select).getAllByRole('option').map((o) => o.textContent)).toEqual(['All tenants', 'billing', 'build', 'crm-sync', 'etl', 'ml-train', 'report']);
    });
    fireEvent.change(select, { target: { value: 'etl' } });
    await waitFor(() => {
      expect(calls.some((c) => c.path === '/runs?page=0&size=50&tenant=etl')).toBe(true);
    });
    expect(screen.getByTestId('where')).toHaveTextContent('/runs?tenant=etl');
    fireEvent.click(screen.getByRole('button', { name: 'Clear' }));
    await waitFor(() => {
      expect(screen.getByTestId('where')).toHaveTextContent(/^\/runs$/);
    });
  });

  it('shows tenant and priority badges that link to Scheduling', () => {
    const client = new QueryClient();
    const router = createMemoryRouter([{ path: '/', element: <><TenantLink tenant="billing" palette={{ billing: 't3' }} /><PriorityBadge priority={5} /></> }]);
    render(
      <QueryClientProvider client={client}>
        <RouterProvider router={router} />
      </QueryClientProvider>,
    );
    const link = screen.getByRole('link', { name: 'Tenant billing, open Scheduling' });
    expect(link).toHaveAttribute('href', '/scheduling?tenant=billing');
    expect(link.querySelector('[data-slot]')).toHaveAttribute('data-slot', 't3');
    expect(screen.getByLabelText('Priority 5')).toHaveTextContent('Priority 5');
  });

  it('starts a run with a tenant and priority and says priority orders within the tenant only', async () => {
    const calls = stubApi((method, path, body) => {
      if (method === 'GET' && path === '/workflows') return { status: 200, body: { items: [{ name: 'settle-invoices', latestVersion: 7, versionCount: 7 }] } };
      if (method === 'GET' && path === '/workflows/settle-invoices') {
        return {
          status: 200,
          body: { name: 'settle-invoices', latest: { id: 'w', name: 'settle-invoices', version: 7, createdAt: '', definition: { name: 'settle-invoices', tasks: [], scheduling: { tenant: 'billing', priority: 5 } } }, versions: [] },
        };
      }
      if (method === 'POST' && path === '/workflows/settle-invoices/runs') return { status: 201, body: { id: 'new-run', workflow: { name: 'settle-invoices', version: 7 }, state: 'RUNNING', tenant: (body as { tenant?: string }).tenant } };
      return schedulingApi()(method, path, body);
    });
    renderAt('/runs', [
      { path: '/runs', element: <StartRunPanel onClose={() => undefined} /> },
      { path: '/runs/:id', element: <p>run page</p> },
    ]);
    const tenantInput = await screen.findByLabelText(/Tenant/);
    await waitFor(() => {
      expect(tenantInput).toHaveAttribute('placeholder', 'billing');
    });
    expect(screen.getByTestId('scheduling-defaults')).toHaveTextContent('Empty: tenant billing and priority 5, from the workflow definition.');
    expect(screen.getByTestId('within-tenant-note')).toHaveTextContent('Priority orders runs within tenant billing only.');

    fireEvent.change(tenantInput, { target: { value: 'etl-urgent' } });
    fireEvent.change(screen.getByLabelText('Priority'), { target: { value: '9' } });
    expect(await screen.findByTestId('scheduling-resolved')).toHaveTextContent('etl-urgent');
    await waitFor(() => {
      expect(screen.getByTestId('scheduling-resolved')).toHaveTextContent('new tenant, weight 1');
    });
    expect(screen.getByTestId('within-tenant-note')).toHaveTextContent('Priority 9 orders runs within tenant etl-urgent only.');
    fireEvent.click(screen.getByRole('button', { name: 'Start run' }));
    await waitFor(() => {
      expect(screen.getByTestId('where')).toHaveTextContent('/runs/new-run');
    });
    expect(calls.find((c) => c.method === 'POST')?.body).toEqual({ tenant: 'etl-urgent', priority: 9 });
  });

  it('refuses a bad tenant before starting', async () => {
    const calls = stubApi((method, path) => {
      if (method === 'GET' && path === '/workflows') return { status: 200, body: { items: [{ name: 'etl', latestVersion: 1, versionCount: 1 }] } };
      return schedulingApi()(method, path, undefined);
    });
    renderAt('/runs', [{ path: '/runs', element: <StartRunPanel onClose={() => undefined} /> }]);
    const tenantInput = await screen.findByLabelText(/Tenant/);
    fireEvent.change(tenantInput, { target: { value: 'no spaces' } });
    expect(screen.getByRole('alert')).toHaveTextContent('Letters, digits');
    fireEvent.click(screen.getByRole('button', { name: 'Start run' }));
    expect(calls.some((c) => c.method === 'POST')).toBe(false);
  });

  it('puts tenant and priority in the trigger form, with the workflow defaults and the within-tenant note', async () => {
    const calls = stubApi((method, path, body) => {
      if (method === 'GET' && path === '/workflows') return { status: 200, body: { items: [{ name: 'report', latestVersion: 1, versionCount: 1 }] } };
      if (method === 'GET' && path === '/workflows/report') {
        return { status: 200, body: { name: 'report', latest: { id: 'w', name: 'report', version: 1, createdAt: '', definition: { name: 'report', tasks: [] } }, versions: [{ id: 'w', version: 1, createdAt: '' }] } };
      }
      if (method === 'GET' && path === '/triggers') return { status: 200, body: { items: [], webhooksAvailable: true } };
      if (method === 'POST' && path === '/triggers/preview') return { status: 200, body: { normalized: '0 0 2 * * *', minIntervalSeconds: 86400, nextFireTimes: [] } };
      if (method === 'POST' && path === '/triggers') return { status: 201, body: { id: 't1', name: 'daily', kind: 'CRON', workflow: { name: 'report' }, tenant: 'reporting', priority: 9 } };
      return schedulingApi()(method, path, body);
    });
    renderAt('/triggers/new', [
      { path: '/triggers/new', element: <TriggerFormPage /> },
      { path: '/triggers/:id', element: <p>trigger page</p> },
    ]);
    fireEvent.change(await screen.findByLabelText('Name'), { target: { value: 'daily' } });
    fireEvent.change(screen.getByLabelText('Workflow'), { target: { value: 'report' } });
    fireEvent.change(screen.getByLabelText('Cron expression'), { target: { value: '0 2 * * *' } });
    await waitFor(() => {
      expect(screen.getByTestId('scheduling-defaults')).toHaveTextContent("tenant report and priority 5: the workflow's name and the default priority.");
    });
    expect(screen.getByRole('option', { name: "Workflow's (5)" })).toBeInTheDocument();
    fireEvent.change(screen.getByLabelText('Tenant'), { target: { value: 'reporting' } });
    fireEvent.change(screen.getByLabelText('Priority'), { target: { value: '9' } });
    expect(screen.getByTestId('within-tenant-note')).toHaveTextContent('Priority 9 orders runs within tenant reporting only.');
    fireEvent.click(screen.getByRole('button', { name: 'Create trigger' }));
    await waitFor(() => {
      expect(calls.find((c) => c.method === 'POST' && c.path === '/triggers')?.body).toMatchObject({ tenant: 'reporting', priority: 9 });
    });
  });
});
