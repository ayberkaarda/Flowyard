import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { App } from './App';
import { Toaster } from './components/Toaster';
import { THEME_STORAGE_KEY } from './theme/theme';

// React Flow measures the DOM, which jsdom cannot do; the layout has its own tests.
vi.mock('./features/dag/DagView', () => ({
  DagView: ({ tasks }: { tasks: { key: string; state: string }[] }) => (
    <div aria-label="Graph stub">
      {tasks.map((t) => (
        <button key={t.key} type="button" data-task-key={t.key}>{`${t.key}:${t.state}`}</button>
      ))}
    </div>
  ),
}));

type Route = (init?: RequestInit) => { status?: number; body: unknown; type?: string };

function json(body: unknown, status = 200, type = 'application/json') {
  return new Response(JSON.stringify(body), { status, headers: { 'Content-Type': type } });
}

const RUN_ID = '3f2a91c0-0000-4000-8000-000000000001';
const TASK_ID = '7b0d1e00-0000-4000-8000-000000000002';

const baseRoutes: Record<string, Route> = {
  'GET /api/runs': () => ({
    body: {
      items: [
        { id: RUN_ID, workflowName: 'etl-nightly', workflowVersion: 3, state: 'RUNNING', createdAt: new Date().toISOString(), finishedAt: null, taskCounts: { SUCCEEDED: 3, RUNNING: 1, PENDING: 11 } },
      ],
      page: 0,
      size: 50,
      total: 1,
    },
  }),
  'GET /api/workflows': () => ({ body: { items: [{ name: 'etl-nightly', latestVersion: 3, versionCount: 3, updatedAt: '2026-12-02T14:20:00Z' }] } }),
  'GET /api/dlq': () => ({
    body: {
      items: [
        {
          task: { id: TASK_ID, key: 'load-warehouse', handler: 'fail.randomly' },
          run: { id: RUN_ID, state: 'FAILED' },
          workflow: { name: 'etl-nightly', version: 3 },
          reason: 'ATTEMPTS_EXHAUSTED',
          lastError: 'RandomFailureException: random failure (p = 0.10)',
          attempts: 3,
          maxAttempts: 3,
          movedAt: '2026-12-08T13:00:41Z',
        },
      ],
      page: 0,
      size: 100,
      total: 1,
    },
  }),
  [`GET /api/tasks/${TASK_ID}`]: () => ({
    body: { id: TASK_ID, key: 'load-warehouse', handler: 'fail.randomly', state: 'DEAD', attempt: 3, maxAttempts: 3, runId: RUN_ID, attempts: [{ attempt: 3, firstTs: '2026-12-08T13:00:40Z', lastTs: '2026-12-08T13:00:41Z', workerId: 'worker-2', outcome: 'DEAD' }] },
  }),
  [`GET /api/runs/${RUN_ID}`]: () => ({
    body: {
      id: RUN_ID,
      workflow: { id: 'w', name: 'etl-nightly', version: 3 },
      state: 'FAILED',
      createdAt: '2026-12-08T13:00:00Z',
      finishedAt: '2026-12-08T13:00:41Z',
      tasks: [
        { id: TASK_ID, key: 'load-warehouse', handler: 'fail.randomly', state: 'DEAD', attempt: 3, maxAttempts: 3 },
        { id: 'n1', key: 'notify', handler: 'echo', state: 'UPSTREAM_FAILED', attempt: 0, maxAttempts: 3 },
      ],
      edges: [{ parent: 'load-warehouse', child: 'notify' }],
    },
  }),
};

let routes: Record<string, Route>;
const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
  const url = new URL(typeof input === 'string' ? input : input instanceof URL ? input.href : input.url, 'http://localhost');
  const key = `${init?.method ?? 'GET'} ${url.pathname}`;
  const route = routes[key];
  if (!route) return json({ title: 'Not found', status: 404 }, 404, 'application/problem+json');
  const { status = 200, body, type } = route(init);
  return Promise.resolve(json(body, status, type));
});

function renderAt(path: string) {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(
    <QueryClientProvider client={client}>
      <MemoryRouter initialEntries={[path]}>
        <Toaster>
          <App />
        </Toaster>
      </MemoryRouter>
    </QueryClientProvider>,
  );
}

beforeEach(() => {
  routes = { ...baseRoutes };
  vi.stubGlobal('fetch', fetchMock);
  localStorage.clear();
  document.documentElement.removeAttribute('data-theme');
});

afterEach(() => {
  vi.unstubAllGlobals();
  fetchMock.mockClear();
});

describe('dashboard', () => {
  it('opens on Runs, lists runs from the API and marks the current section', async () => {
    renderAt('/');
    expect(await screen.findByRole('heading', { level: 1, name: 'Runs' })).toBeInTheDocument();
    const table = await screen.findByRole('table');
    expect(within(table).getByText('etl-nightly')).toBeInTheDocument();
    expect(within(table).getByText('3/15')).toBeInTheDocument();
    expect(within(table).getByText('Running')).toBeInTheDocument();
    const nav = screen.getByRole('navigation', { name: 'Primary' });
    expect(within(nav).getByRole('link', { name: 'Runs' })).toHaveAttribute('aria-current', 'page');
    expect(await within(nav).findByText('1')).toBeInTheDocument();
  });

  it('says what to do when there are no runs', async () => {
    routes['GET /api/runs'] = () => ({ body: { items: [], page: 0, size: 50, total: 0 } });
    renderAt('/runs');
    expect(await screen.findByText('No runs yet.')).toBeInTheDocument();
    expect(screen.getByText('POST /workflows/etl-nightly/runs')).toBeInTheDocument();
  });

  it('shows a rejected cycle with its path, marks the loop and blocks re-sending the same text', async () => {
    routes['POST /api/workflows'] = () => ({
      status: 400,
      type: 'application/problem+json',
      body: {
        type: 'urn:flowyard:problem:invalid-workflow',
        title: 'Invalid workflow definition',
        status: 400,
        detail: 'tasks: dependency cycle: a -> b -> c -> a',
        violations: [{ code: 'CYCLE', path: 'tasks', message: 'dependency cycle: a -> b -> c -> a' }],
      },
    });
    renderAt('/workflows/new');
    const editor = await screen.findByRole('textbox', { name: 'Definition JSON' });
    fireEvent.change(editor, {
      target: {
        value: '{\n  "name": "cycle-demo",\n  "tasks": [\n    { "key": "a", "handler": "echo", "dependsOn": ["c"] },\n    { "key": "b", "handler": "echo", "dependsOn": ["a"] },\n    { "key": "c", "handler": "echo", "dependsOn": ["b"] }\n  ]\n}',
      },
    });
    const register = screen.getByRole('button', { name: 'Register' });
    fireEvent.click(register);

    const alert = await screen.findByRole('alert');
    expect(within(alert).getByRole('heading', { name: 'This definition has a cycle.' })).toBeInTheDocument();
    expect(within(alert).getByTestId('violation')).toHaveTextContent(/CYCLE · tasks\s*dependency cycle: a -> b -> c -> a/);
    expect(within(alert).getByRole('img', { name: /closes a loop/ })).toBeInTheDocument();
    expect(within(alert).getByText('400 · application/problem+json')).toBeInTheDocument();
    expect(screen.getByText('Lines 4 to 6 form the loop')).toBeInTheDocument();
    expect(register).toBeDisabled();

    fireEvent.change(editor, { target: { value: '{ "name": "x", "tasks": [] }' } });
    expect(register).toBeEnabled();
  });

  it('catches broken JSON before sending anything', async () => {
    renderAt('/workflows/new');
    const editor = await screen.findByRole('textbox', { name: 'Definition JSON' });
    fireEvent.change(editor, { target: { value: '{\n  "name": "x",\n  oops\n}' } });
    fireEvent.click(screen.getByRole('button', { name: 'Register' }));
    expect(await screen.findByRole('heading', { name: "This isn't valid JSON." })).toBeInTheDocument();
    expect(fetchMock.mock.calls.some(([, init]) => init?.method === 'POST')).toBe(false);
  });

  it('requeues a dead letter only after confirmation, then confirms with a toast', async () => {
    let requeued = 0;
    routes[`POST /api/dlq/${TASK_ID}/requeue`] = () => {
      requeued++;
      return { body: { taskId: TASK_ID, state: 'READY', attempt: 0, runId: RUN_ID, runState: 'RUNNING' } };
    };
    renderAt('/dead-letters');
    const card = await screen.findByTestId('dead-letter');
    expect(within(card).getByText('load-warehouse')).toBeInTheDocument();
    expect(await within(card).findByText('notify')).toBeInTheDocument();

    fireEvent.click(within(card).getByRole('button', { name: 'Requeue' }));
    const dialog = await screen.findByRole('alertdialog', { name: 'Requeue load-warehouse?' });
    expect(requeued).toBe(0);
    fireEvent.click(within(dialog).getByRole('button', { name: 'Requeue task' }));

    const toast = await screen.findByRole('status');
    expect(toast).toHaveTextContent('Requeued. load-warehouse is ready again.');
    expect(requeued).toBe(1);
    expect(within(toast).getByRole('link', { name: 'Open run' })).toHaveAttribute('href', `/runs/${RUN_ID}?task=load-warehouse`);
  });

  it('opens a run with the most telling task selected', async () => {
    renderAt(`/runs/${RUN_ID}`);
    expect(await screen.findByRole('heading', { level: 1, name: 'etl-nightly' })).toBeInTheDocument();
    expect(screen.getByTestId('run-headline')).toHaveTextContent('load-warehouse ran out of attempts.');
    const inspector = await screen.findByTestId('inspector');
    expect(within(inspector).getByRole('heading', { name: 'load-warehouse' })).toBeInTheDocument();
    expect(within(inspector).getByText('attempts used')).toBeInTheDocument();
    expect(screen.getByRole('list', { name: 'Task states' }).children).toHaveLength(8);
  });

  it('closes the inspector with Esc and returns focus to its stop on the graph', async () => {
    renderAt(`/runs/${RUN_ID}?task=load-warehouse`);
    await screen.findByTestId('inspector');
    fireEvent.keyDown(document, { key: 'Escape' });
    expect(await screen.findByText(/Pick a stop on the graph/)).toBeInTheDocument();
    await waitFor(() => {
      expect(screen.getByRole('button', { name: 'load-warehouse:DEAD' })).toHaveFocus();
    });
  });

  it('switches theme and remembers the choice', async () => {
    renderAt('/runs');
    fireEvent.click(await screen.findByRole('button', { name: 'Switch to dark theme' }));
    expect(document.documentElement).toHaveAttribute('data-theme', 'dark');
    expect(localStorage.getItem(THEME_STORAGE_KEY)).toBe('dark');
    fireEvent.click(screen.getByRole('button', { name: 'Switch to light theme' }));
    expect(document.documentElement).not.toHaveAttribute('data-theme');
  });
});
