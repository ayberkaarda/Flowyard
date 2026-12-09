import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter, Route, Routes } from 'react-router';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { toRunDetail } from '../../api/normalize';
import { TriggerDetailPage } from '../../pages/TriggerDetailPage';
import { TriggerFormPage } from '../../pages/TriggerFormPage';
import { TriggersPage } from '../../pages/TriggersPage';

const CRON_ID = '3b9e2f4a-6c1d-4e8f-9a7b-0c5d1e2f3a4b';
const HOOK_ID = '9a1b2c3d-4e5f-4a6b-8c7d-0e1f2a3b4c5d';
const SECRET = 'fys_Qm4tX9cA0rWw7hJk2pLs8vNe5bYd1uFi3oGz6TqR_x9Qa';

const cron = (over: Record<string, unknown> = {}) => ({
  id: CRON_ID,
  name: 'nightly-etl',
  kind: 'CRON',
  enabled: true,
  description: "Load yesterday's orders",
  workflow: { name: 'etl', version: null },
  params: { region: 'eu' },
  cron: { expression: '0 2 * * *', normalized: '0 0 2 * * *', timezone: 'Europe/Istanbul', missedRunPolicy: 'RUN_ONCE', catchUpLimit: 10, nextFireAt: '2030-12-09T23:00:00.000Z' },
  webhook: null,
  lastFiring: null,
  createdAt: '2026-12-01T09:00:00.000Z',
  updatedAt: '2026-12-01T09:00:00.000Z',
  ...over,
});

const hook = (over: Record<string, unknown> = {}) => ({
  id: HOOK_ID,
  name: 'on-push',
  kind: 'WEBHOOK',
  enabled: true,
  description: null,
  workflow: { name: 'build', version: null },
  params: {},
  cron: null,
  webhook: {
    path: `/hooks/${HOOK_ID}`,
    available: true,
    secretReadable: true,
    bodyParam: 'payload',
    mappings: { ref: '/ref' },
    rateLimitPerMinute: 60,
    secretHint: 'x9Qa',
    secretRevision: 1,
    secretRotatedAt: null,
    previousSecretValidUntil: null,
  },
  lastFiring: null,
  createdAt: '2026-12-01T09:00:00.000Z',
  updatedAt: '2026-12-01T09:00:00.000Z',
  upcoming: [],
  ...over,
});

type Handler = (method: string, path: string, body: unknown) => { status: number; body?: unknown } | undefined;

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
      const answer = handler(method, path, body) ?? { status: 404, body: { detail: `no stub for ${method} ${path}` } };
      return Promise.resolve(json(answer.status, answer.body));
    }),
  );
  return calls;
}

function renderAt(path: string) {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false }, mutations: { retry: false } } });
  render(
    <QueryClientProvider client={client}>
      <MemoryRouter initialEntries={[path]}>
        <Routes>
          <Route path="/triggers" element={<TriggersPage />} />
          <Route path="/triggers/new" element={<TriggerFormPage />} />
          <Route path="/triggers/:triggerId" element={<TriggerDetailPage />} />
          <Route path="/triggers/:triggerId/edit" element={<TriggerFormPage />} />
        </Routes>
      </MemoryRouter>
    </QueryClientProvider>,
  );
  return client;
}

afterEach(() => {
  vi.unstubAllGlobals();
});

describe('the triggers list', () => {
  it('lists cron and webhook triggers with their schedule, state and next fire time', async () => {
    stubApi((method, path) => (method === 'GET' && path === '/triggers' ? { status: 200, body: { items: [hook(), cron()] } } : undefined));
    renderAt('/triggers');
    const rows = await screen.findAllByTestId('trigger-row');
    expect(rows).toHaveLength(2);
    // Sorted by name.
    expect(rows[0]).toHaveTextContent('nightly-etl');
    expect(rows[0]).toHaveTextContent('Every day at 02:00');
    expect(rows[0]).toHaveTextContent('0 2 * * *');
    expect(rows[0]).toHaveTextContent('Europe/Istanbul');
    expect(within(rows[0] as HTMLElement).getByRole('switch', { name: 'nightly-etl enabled' })).toHaveAttribute('aria-checked', 'true');
    expect(rows[1]).toHaveTextContent('On a signed request');
    expect(rows[1]).toHaveTextContent('On request');
    expect(screen.getByTestId('stat-enabled')).toHaveTextContent('2');
  });

  it('filters by kind', async () => {
    stubApi((method, path) => (method === 'GET' && path === '/triggers' ? { status: 200, body: { items: [hook(), cron()] } } : undefined));
    renderAt('/triggers');
    await screen.findAllByTestId('trigger-row');
    fireEvent.click(screen.getByRole('button', { name: /Webhook/ }));
    expect(screen.getAllByTestId('trigger-row')).toHaveLength(1);
    expect(screen.getByTestId('trigger-row')).toHaveTextContent('on-push');
  });

  it('marks unavailable webhooks and unreadable secrets', async () => {
    stubApi(() => ({
      status: 200,
      body: { items: [hook({ webhook: { ...hook().webhook, available: false } }), hook({ id: 'b', name: 'stripe-events', webhook: { ...hook().webhook, secretReadable: false } })] },
    }));
    renderAt('/triggers');
    expect(await screen.findByText('Unavailable: webhooks are off here')).toBeInTheDocument();
    expect(screen.getByText('Secret unreadable: rotate it')).toBeInTheDocument();
    expect(screen.getByRole('status')).toHaveTextContent('Webhooks are off on this deployment');
  });

  it('pauses a trigger from its switch', async () => {
    const calls = stubApi((method, path) => {
      if (method === 'GET' && path === '/triggers') return { status: 200, body: { items: [cron()] } };
      if (method === 'POST' && path === `/triggers/${CRON_ID}/pause`) return { status: 200, body: cron({ enabled: false }) };
      return undefined;
    });
    renderAt('/triggers');
    const toggle = await screen.findByRole('switch', { name: 'nightly-etl enabled' });
    fireEvent.click(toggle);
    await waitFor(() => {
      expect(toggle).toHaveAttribute('aria-checked', 'false');
    });
    expect(calls.some((c) => c.method === 'POST' && c.path === `/triggers/${CRON_ID}/pause`)).toBe(true);
    expect(screen.getByTestId('trigger-row')).toHaveTextContent('Paused');
  });

  it('explains both kinds when empty, and why webhooks are off', async () => {
    stubApi(() => ({ status: 200, body: { items: [], webhooksAvailable: false } }));
    renderAt('/triggers');
    const empty = await screen.findByRole('region', { name: 'No triggers' });
    expect(empty).toHaveTextContent('Cron schedules work here');
    expect(empty).toHaveTextContent('FLOWYARD_TRIGGERS_SECRET_KEY');
    expect(within(empty).getByRole('link', { name: 'New schedule' })).toHaveAttribute('href', '/triggers/new');
  });

  it('shows the error state when the list does not load', async () => {
    stubApi(() => ({ status: 500, body: { detail: 'database unavailable' } }));
    renderAt('/triggers');
    expect(await screen.findByText("Triggers didn't load.")).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Try again' })).toBeInTheDocument();
  });
});

describe('the trigger form', () => {
  const base: Handler = (method, path) => {
    if (method === 'GET' && path === '/triggers') return { status: 200, body: { items: [] } };
    if (method === 'GET' && path === '/workflows') return { status: 200, body: { items: [{ name: 'etl', latestVersion: 2, versionCount: 2 }, { name: 'build', latestVersion: 1, versionCount: 1 }] } };
    if (method === 'GET' && path.startsWith('/workflows/')) {
      const name = decodeURIComponent(path.split('/')[2] ?? '');
      return { status: 200, body: { name, latest: { id: 'v', name, version: 2, createdAt: '', definition: { name, tasks: [] } }, versions: [{ id: 'a', version: 1, createdAt: '' }, { id: 'b', version: 2, createdAt: '' }] } };
    }
    return undefined;
  };

  it('previews the expression through the API, debounced', async () => {
    const calls = stubApi((method, path, body) => {
      if (method === 'POST' && path === '/triggers/preview') {
        const expr = (body as { expression: string }).expression;
        if (expr === '* * * * * *') return { status: 400, body: { detail: 'fires too often: 00:00:00 -> 00:00:01 is 1 s; the minimum is 10 s' } };
        return { status: 200, body: { normalized: '0 30 2 * * *', minIntervalSeconds: 86400, nextFireTimes: ['2030-12-10T01:30:00.000Z', '2030-12-11T01:30:00.000Z'] } };
      }
      return base(method, path, body);
    });
    renderAt('/triggers/new');
    const field = await screen.findByLabelText('Cron expression');
    fireEvent.change(field, { target: { value: '30 2' } });
    fireEvent.change(field, { target: { value: '30 2 * *' } });
    fireEvent.change(field, { target: { value: '30 2 * * *' } });
    const preview = screen.getByTestId('cron-preview');
    await waitFor(() => {
      expect(preview).toHaveTextContent('0 30 2 * * *');
    });
    expect(preview).toHaveTextContent('Every day at 02:30');
    expect(screen.getByTestId('preview-interval')).toHaveTextContent('24 h');
    // Typing quickly sent one request, for the settled text only.
    const previews = calls.filter((c) => c.path === '/triggers/preview');
    expect(previews).toHaveLength(1);
    expect(previews[0]?.body).toMatchObject({ expression: '30 2 * * *', count: 5 });

    fireEvent.change(field, { target: { value: '* * * * * *' } });
    expect(await screen.findByTestId('preview-error')).toHaveTextContent('the minimum is 10 s');
  });

  it('shows the missed-run policies and the catch-up limit only for Run all', async () => {
    stubApi(base);
    renderAt('/triggers/new');
    const policies = await screen.findByRole('radiogroup', { name: 'Missed-run policy' });
    expect(within(policies).getAllByRole('radio')).toHaveLength(3);
    expect(within(policies).getByRole('radio', { name: /Run once/ })).toBeChecked();
    expect(screen.queryByLabelText('Catch-up limit')).toBeNull();
    fireEvent.click(within(policies).getByRole('radio', { name: /Run all/ }));
    expect(screen.getByLabelText('Catch-up limit')).toHaveValue('10');
  });

  it('shows the field a refusal names', async () => {
    stubApi((method, path, body) => {
      if (method === 'POST' && path === '/triggers') return { status: 409, body: { detail: "trigger name 'nightly-etl' is taken" } };
      if (method === 'POST' && path === '/triggers/preview') return { status: 200, body: { normalized: '0 0 2 * * *', minIntervalSeconds: 86400, nextFireTimes: [] } };
      return base(method, path, body);
    });
    renderAt('/triggers/new');
    fireEvent.change(await screen.findByLabelText('Name'), { target: { value: 'nightly-etl' } });
    const workflow = screen.getByLabelText('Workflow');
    await waitFor(() => {
      expect(within(workflow).getByRole('option', { name: 'etl' })).toBeInTheDocument();
    });
    fireEvent.change(workflow, { target: { value: 'etl' } });
    fireEvent.change(screen.getByLabelText('Cron expression'), { target: { value: '0 2 * * *' } });
    fireEvent.click(screen.getByRole('button', { name: 'Create trigger' }));
    const nameField = screen.getByLabelText('Name');
    await waitFor(() => {
      expect(nameField).toHaveAttribute('aria-invalid', 'true');
    });
    expect(screen.getByText("trigger name 'nightly-etl' is taken")).toBeInTheDocument();
  });

  it('shows a new webhook secret once and only lets go once it is stored', async () => {
    let created = false;
    stubApi((method, path, body) => {
      if (method === 'POST' && path === '/triggers') {
        created = true;
        return { status: 201, body: { ...hook(), secret: SECRET } };
      }
      if (method === 'GET' && path === `/triggers/${HOOK_ID}`) return { status: 200, body: hook() };
      if (method === 'GET' && path.startsWith(`/triggers/${HOOK_ID}/firings`)) return { status: 200, body: { items: [], nextBeforeId: null } };
      if (method === 'GET' && path.startsWith('/runs?trigger=')) return { status: 200, body: { items: [], total: 0 } };
      return base(method, path, body);
    });
    renderAt('/triggers/new');
    fireEvent.click(await screen.findByRole('radio', { name: /Webhook/ }));
    fireEvent.change(screen.getByLabelText('Name'), { target: { value: 'on-push' } });
    const workflow = screen.getByLabelText('Workflow');
    await waitFor(() => {
      expect(within(workflow).getByRole('option', { name: 'build' })).toBeInTheDocument();
    });
    fireEvent.change(workflow, { target: { value: 'build' } });
    fireEvent.click(screen.getByRole('button', { name: 'Create trigger' }));

    const dialog = await screen.findByTestId('secret-dialog');
    expect(created).toBe(true);
    expect(within(dialog).getByTestId('secret-value')).toHaveTextContent(SECRET);
    const done = within(dialog).getByRole('button', { name: 'Open the trigger' });
    expect(done).toBeDisabled();
    // Escape does not close it.
    fireEvent.keyDown(dialog, { key: 'Escape' });
    expect(screen.getByTestId('secret-dialog')).toBeInTheDocument();
    fireEvent.click(within(dialog).getByLabelText("I've stored the secret"));
    expect(done).toBeEnabled();
    fireEvent.click(done);

    expect(await screen.findByRole('heading', { level: 1, name: 'on-push' })).toBeInTheDocument();
    expect(screen.queryByTestId('secret-dialog')).toBeNull();
    // Never again on screen: the detail shows the hint only.
    expect(document.body.textContent).not.toContain(SECRET);
    expect(screen.getByText('fys_…x9Qa')).toBeInTheDocument();
  });

  it('disables the webhook kind when webhooks are off, with the reason', async () => {
    stubApi((method, path, body) => (method === 'GET' && path === '/triggers' ? { status: 200, body: { items: [], webhooksAvailable: false } } : base(method, path, body)));
    renderAt('/triggers/new');
    await waitFor(() => {
      expect(screen.getByRole('radio', { name: /Webhook, off here/ })).toBeDisabled();
    });
    expect(screen.getByRole('radiogroup', { name: 'Kind' })).toHaveTextContent('FLOWYARD_TRIGGERS_SECRET_KEY');
  });

  it('fixes the kind when editing and says which edits reset the next fire time', async () => {
    stubApi((method, path, body) => {
      if (method === 'GET' && path === `/triggers/${CRON_ID}`) return { status: 200, body: { ...cron(), upcoming: [] } };
      if (method === 'POST' && path === '/triggers/preview') return { status: 200, body: { normalized: '0 0 2 * * *', minIntervalSeconds: 86400, nextFireTimes: [] } };
      return base(method, path, body);
    });
    renderAt(`/triggers/${CRON_ID}/edit`);
    const note = await screen.findByTestId('edit-note');
    expect(screen.getByRole('radio', { name: /Webhook/ })).toBeDisabled();
    expect(note).not.toHaveTextContent('This edit changes');
    fireEvent.change(screen.getByLabelText('Cron expression'), { target: { value: '0 3 * * *' } });
    expect(note).toHaveTextContent('This edit changes the expression');
  });
});

describe('the trigger detail', () => {
  const detail = (trigger: Record<string, unknown>, firings: unknown[] = []): Handler => (method, path) => {
    if (method === 'GET' && path === `/triggers/${String(trigger.id)}`) return { status: 200, body: trigger };
    if (method === 'GET' && path.startsWith(`/triggers/${String(trigger.id)}/firings`)) return { status: 200, body: { items: firings, nextBeforeId: null } };
    if (method === 'GET' && path.startsWith('/runs?trigger=')) return { status: 200, body: { items: [{ id: 'run-1', workflowName: 'etl', workflowVersion: 1, state: 'SUCCEEDED', createdAt: '', taskCounts: {} }], total: 1 } };
    if (method === 'POST' && path === '/triggers/preview') return { status: 200, body: { normalized: '0 0 2 * * *', minIntervalSeconds: 86400, nextFireTimes: [] } };
    return undefined;
  };

  it('shows the next fire times, the minimum interval, the policy in words and the history', async () => {
    stubApi(
      detail({ ...cron(), upcoming: ['2030-12-09T23:00:00.000Z', '2030-12-10T23:00:00.000Z'] }, [
        { id: 3, triggerId: CRON_ID, source: 'CATCH_UP', scheduledFor: '2026-12-08T23:00:00.000Z', firedAt: '2026-12-09T00:12:07.031Z', outcome: 'STARTED', reason: null, runId: 'run-1', missedCount: 3, missedCountCapped: false, leaderEpoch: 7 },
        { id: 2, triggerId: CRON_ID, source: 'SCHEDULE', scheduledFor: '2026-12-01T23:00:00.000Z', firedAt: '2026-12-02T00:00:00.000Z', outcome: 'SKIPPED', reason: 'backlog too large', runId: null, missedCount: 10000, missedCountCapped: true, leaderEpoch: 6 },
      ]),
    );
    renderAt(`/triggers/${CRON_ID}`);
    const upcoming = await screen.findByTestId('upcoming');
    expect(within(upcoming).getAllByRole('listitem')).toHaveLength(2);
    expect(upcoming).toHaveTextContent('02:00');
    expect(screen.getByText('After downtime: run once for the latest missed time.')).toBeInTheDocument();
    await waitFor(() => {
      expect(screen.getByText('24 h')).toBeInTheDocument();
    });
    const rows = await screen.findAllByTestId('firing-row');
    expect(rows[0]).toHaveTextContent('Catch-up');
    expect(rows[0]).toHaveTextContent('3 missed');
    expect(within(rows[0] as HTMLElement).getByTitle('Leader epoch 7')).toBeInTheDocument();
    await waitFor(() => {
      expect(rows[0]).toHaveTextContent('Succeeded');
    });
    expect(rows[1]).toHaveTextContent('10,000 or more');
    expect(rows[1]).toHaveTextContent('backlog too large');
  });

  it('fires a paused trigger by hand and links the run', async () => {
    stubApi((method, path, body) => {
      if (method === 'POST' && path === `/triggers/${CRON_ID}/fire`) {
        return { status: 201, body: { firing: { id: 9, triggerId: CRON_ID, source: 'MANUAL', firedAt: '2026-12-09T10:00:00.000Z', outcome: 'STARTED', runId: 'aa11bb22-0000-4000-8000-000000000000' }, run: { id: 'aa11bb22-0000-4000-8000-000000000000', state: 'RUNNING' } } };
      }
      return detail({ ...cron({ enabled: false }), upcoming: [] })(method, path, body);
    });
    renderAt(`/triggers/${CRON_ID}`);
    fireEvent.click(await screen.findByRole('button', { name: 'Fire now (paused)' }));
    const panel = screen.getByTestId('fire-now-panel');
    fireEvent.click(within(panel).getByRole('button', { name: 'Fire now (paused)' }));
    const result = await within(panel).findByTestId('fire-result');
    expect(within(result).getByRole('link', { name: 'run aa11bb' })).toHaveAttribute('href', '/runs/aa11bb22-0000-4000-8000-000000000000');
    await waitFor(() => {
      expect(screen.getAllByTestId('firing-row')[0]).toHaveTextContent('Manual');
    });
  });

  it('shows the full webhook URL and a signing example, and blocks actions when webhooks are off', async () => {
    stubApi(detail(hook({ webhook: { ...hook().webhook, available: false } })));
    renderAt(`/triggers/${HOOK_ID}`);
    expect(await screen.findByTestId('webhook-url')).toHaveTextContent(`${window.location.origin}/api/hooks/${HOOK_ID}`);
    expect(screen.getByTestId('signing-example')).toHaveTextContent('openssl dgst -sha256 -hmac');
    fireEvent.click(screen.getByRole('tab', { name: 'Node' }));
    expect(screen.getByTestId('signing-example')).toHaveTextContent("createHmac('sha256', secret)");
    expect(screen.getByRole('button', { name: 'Fire now' })).toBeDisabled();
    expect(screen.getByRole('button', { name: 'Rotate secret' })).toBeDisabled();
    expect(screen.getByText(/This URL answers 404 until then/)).toBeInTheDocument();
  });

  it('rotates a secret after a confirmation and shows it once', async () => {
    stubApi((method, path, body) => {
      if (method === 'POST' && path === `/triggers/${HOOK_ID}/secret`) {
        return { status: 200, body: { secret: SECRET, secretHint: 'x9Qa', secretRevision: 2, previousSecretValidUntil: null } };
      }
      return detail(hook())(method, path, body);
    });
    renderAt(`/triggers/${HOOK_ID}`);
    fireEvent.click(await screen.findByRole('button', { name: 'Rotate secret' }));
    fireEvent.click(within(screen.getByRole('alertdialog')).getByRole('button', { name: 'Rotate secret' }));
    const dialog = await screen.findByTestId('secret-dialog');
    expect(dialog).toHaveTextContent(SECRET);
    expect(dialog).toHaveTextContent('No grace: the previous secret was unreadable');
    fireEvent.click(within(dialog).getByLabelText("I've stored the secret"));
    fireEvent.click(within(dialog).getByRole('button', { name: 'Done' }));
    expect(screen.queryByTestId('secret-dialog')).toBeNull();
    expect(document.body.textContent).not.toContain(SECRET);
  });

  it('deletes only after the name is typed', async () => {
    const calls = stubApi((method, path, body) => {
      if (method === 'DELETE' && path === `/triggers/${CRON_ID}`) return { status: 204 };
      if (method === 'GET' && path === '/triggers') return { status: 200, body: { items: [] } };
      return detail({ ...cron(), upcoming: [] })(method, path, body);
    });
    renderAt(`/triggers/${CRON_ID}`);
    fireEvent.click(await screen.findByRole('button', { name: 'Delete' }));
    const dialog = screen.getByRole('alertdialog');
    const confirm = within(dialog).getByRole('button', { name: 'Delete trigger' });
    expect(confirm).toBeDisabled();
    fireEvent.change(within(dialog).getByLabelText(/to confirm/), { target: { value: 'nightly-et' } });
    expect(confirm).toBeDisabled();
    fireEvent.change(within(dialog).getByLabelText(/to confirm/), { target: { value: 'nightly-etl' } });
    fireEvent.click(confirm);
    await screen.findByText('No triggers yet.');
    expect(calls.some((c) => c.method === 'DELETE')).toBe(true);
  });

  it('says so when the open trigger is deleted elsewhere', async () => {
    stubApi(detail({ ...cron(), upcoming: [] }));
    const client = renderAt(`/triggers/${CRON_ID}`);
    await screen.findByRole('heading', { level: 1, name: 'nightly-etl' });
    client.setQueryData(['trigger-deleted', CRON_ID], true);
    expect(await screen.findByTestId('trigger-deleted')).toHaveTextContent('This trigger was deleted.');
    expect(screen.getByRole('link', { name: 'Back to triggers' })).toHaveAttribute('href', '/triggers');
  });
});

describe('a run started by a trigger', () => {
  it('reads the trigger field of GET /runs/{id}', () => {
    const run = toRunDetail({ id: 'r', workflow: { name: 'etl', version: 1 }, state: 'RUNNING', tasks: [], trigger: { id: CRON_ID, name: 'nightly-etl', kind: 'CRON', firingId: 812, source: 'SCHEDULE', scheduledFor: '2026-12-09T23:00:00.000Z' } });
    expect(run.trigger).toEqual({ id: CRON_ID, name: 'nightly-etl', kind: 'CRON', firingId: 812, source: 'SCHEDULE', scheduledFor: '2026-12-09T23:00:00.000Z' });
    expect(toRunDetail({ id: 'r', trigger: null }).trigger).toBeNull();
  });
});
