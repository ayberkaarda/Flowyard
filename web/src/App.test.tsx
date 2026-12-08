import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter, useLocation } from 'react-router';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { App } from './App';
import { clearToken, storeToken, TOKEN_STORAGE_KEY } from './auth/token';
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

type Answer = { status?: number; body: unknown; type?: string };
type Route = (init?: RequestInit) => Answer | Promise<Answer>;

function json(body: unknown, status = 200, type = 'application/json') {
  return new Response(JSON.stringify(body), { status, headers: { 'Content-Type': type } });
}

const TOKEN = 'flowyard-test-token-0123456789';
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
  const { status = 200, body, type } = await route(init);
  return json(body, status, type);
});

function LocationProbe() {
  const location = useLocation();
  return <span hidden data-testid="location">{`${location.pathname}${location.search}`}</span>;
}

let currentClient: QueryClient;

function renderAt(path: string) {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  currentClient = client;
  return render(
    <QueryClientProvider client={client}>
      <MemoryRouter initialEntries={[path]}>
        <Toaster>
          <App />
          <LocationProbe />
        </Toaster>
      </MemoryRouter>
    </QueryClientProvider>,
  );
}

beforeEach(() => {
  routes = { ...baseRoutes };
  vi.stubGlobal('fetch', fetchMock);
  localStorage.clear();
  storeToken(TOKEN);
  document.documentElement.removeAttribute('data-theme');
});

afterEach(() => {
  vi.unstubAllGlobals();
  fetchMock.mockClear();
  clearToken();
  sessionStorage.clear();
});

function authOf(call: unknown[]): string | null {
  const init = call[1] as RequestInit | undefined;
  return new Headers(init?.headers).get('Authorization');
}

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

describe('operator sign-in', () => {
  it('sends the stored token as Bearer on every request', async () => {
    renderAt('/runs');
    await screen.findByRole('table');
    expect(fetchMock.mock.calls.length).toBeGreaterThan(0);
    for (const call of fetchMock.mock.calls) expect(authOf(call)).toBe(`Bearer ${TOKEN}`);
  });

  it('asks for the token first, checks it, then opens the page that was asked for', async () => {
    clearToken();
    routes['GET /api/runs'] = (init) => {
      if (new Headers(init?.headers).get('Authorization') !== `Bearer ${TOKEN}`) {
        return { status: 401, type: 'application/problem+json', body: { type: 'urn:flowyard:problem:unauthorized', title: 'Unauthorized', status: 401 } };
      }
      return baseRoutes['GET /api/runs']?.(init) ?? { body: null };
    };
    renderAt(`/runs/${RUN_ID}?task=load-warehouse`);

    expect(await screen.findByRole('heading', { level: 1, name: 'Sign in' })).toBeInTheDocument();
    expect(screen.getByTestId('location')).toHaveTextContent(`/sign-in?next=${encodeURIComponent(`/runs/${RUN_ID}?task=load-warehouse`)}`);
    expect(screen.getByText('FLOWYARD_API_TOKEN')).toBeInTheDocument();
    const field = screen.getByLabelText('Operator token');
    expect(field).toHaveAttribute('type', 'password');

    fireEvent.change(field, { target: { value: 'not-the-right-token-000000' } });
    fireEvent.click(screen.getByRole('button', { name: 'Sign in' }));
    expect(await screen.findByRole('alert')).toHaveTextContent("The API didn't accept that token.");
    expect(field).toHaveAttribute('aria-invalid', 'true');
    expect(sessionStorage.getItem(TOKEN_STORAGE_KEY)).toBeNull();

    fireEvent.change(field, { target: { value: TOKEN } });
    fireEvent.click(screen.getByRole('button', { name: 'Sign in' }));
    expect(await screen.findByRole('heading', { level: 1, name: 'etl-nightly' })).toBeInTheDocument();
    expect(screen.getByTestId('location')).toHaveTextContent(`/runs/${RUN_ID}?task=load-warehouse`);
    expect(sessionStorage.getItem(TOKEN_STORAGE_KEY)).toBe(TOKEN);
    expect(localStorage.getItem(TOKEN_STORAGE_KEY)).toBeNull();
    for (const call of fetchMock.mock.calls) {
      const url = typeof call[0] === 'string' ? call[0] : JSON.stringify(call[0]);
      expect(url).not.toContain(TOKEN);
    }
  });

  it('goes back to sign-in on any 401, keeping the route, and drops the token', async () => {
    routes['GET /api/workflows'] = () => ({ status: 401, type: 'application/problem+json', body: { title: 'Unauthorized', status: 401 } });
    renderAt('/workflows?x=1');
    expect(await screen.findByRole('heading', { level: 1, name: 'Sign in' })).toBeInTheDocument();
    expect(screen.getByRole('status')).toHaveTextContent('Your session ended');
    expect(screen.getByTestId('location')).toHaveTextContent(`/sign-in?next=${encodeURIComponent('/workflows?x=1')}`);
    expect(sessionStorage.getItem(TOKEN_STORAGE_KEY)).toBeNull();
  });

  it('signs out from the top bar', async () => {
    renderAt('/runs');
    await screen.findByRole('table');
    fireEvent.click(screen.getByRole('button', { name: 'Sign out' }));
    expect(await screen.findByRole('heading', { level: 1, name: 'Sign in' })).toBeInTheDocument();
    expect(sessionStorage.getItem(TOKEN_STORAGE_KEY)).toBeNull();
    expect(screen.queryByRole('status')).not.toBeInTheDocument();
  });
});

const RUNNING_RUN = {
  id: RUN_ID,
  workflow: { id: 'w', name: 'etl-nightly', version: 3 },
  state: 'RUNNING',
  createdAt: '2026-12-08T13:00:00Z',
  finishedAt: null,
  tasks: [
    { id: 'a1', key: 'extract', handler: 'sleep', state: 'SUCCEEDED', attempt: 1, maxAttempts: 3, updatedAt: '2026-12-08T13:00:05Z' },
    { id: 'a2', key: 'transform', handler: 'sleep', state: 'RUNNING', attempt: 1, maxAttempts: 3, workerId: 'worker-1', leaseUntil: '2099-01-01T00:00:00Z' },
    { id: 'a3', key: 'load', handler: 'echo', state: 'PENDING', attempt: 0, maxAttempts: 3 },
    { id: 'a4', key: 'notify', handler: 'echo', state: 'PENDING', attempt: 0, maxAttempts: 3 },
  ],
  edges: [
    { parent: 'extract', child: 'transform' },
    { parent: 'transform', child: 'load' },
    { parent: 'load', child: 'notify' },
  ],
};

describe('cancel run', () => {
  beforeEach(() => {
    routes[`GET /api/runs/${RUN_ID}`] = () => ({ body: RUNNING_RUN });
    routes['GET /api/tasks/a2'] = () => ({ body: { ...RUNNING_RUN.tasks[1], runId: RUN_ID, attempts: [] } });
  });

  it('asks first, says what happens to waiting and running tasks, then cancels with a toast', async () => {
    let cancels = 0;
    routes[`POST /api/runs/${RUN_ID}/cancel`] = () => {
      cancels++;
      routes[`GET /api/runs/${RUN_ID}`] = () => ({
        body: { ...RUNNING_RUN, state: 'CANCELLED', finishedAt: '2026-12-08T13:01:00Z', tasks: RUNNING_RUN.tasks.map((t) => (t.state === 'SUCCEEDED' ? t : { ...t, state: 'CANCELLED' })) },
      });
      return { body: { ...RUNNING_RUN, state: 'CANCELLED', finishedAt: '2026-12-08T13:01:00Z', tasks: [] } };
    };
    renderAt(`/runs/${RUN_ID}?task=transform`);
    const button = await screen.findByRole('button', { name: 'Cancel run' });
    expect(button).toBeEnabled();
    fireEvent.click(button);

    const dialog = await screen.findByRole('alertdialog', { name: 'Cancel this run?' });
    expect(dialog).toHaveTextContent("2 waiting tasks won't start; they move to Cancelled.");
    expect(dialog).toHaveTextContent('1 running task (transform) loses its lease and its worker drops it.');
    expect(dialog).toHaveTextContent('may still finish its side effect');
    expect(dialog).toHaveTextContent('1 finished task keeps its output.');
    expect(within(dialog).getByRole('button', { name: 'Keep it running' })).toHaveFocus();
    expect(cancels).toBe(0);

    // Esc closes the dialog only; the task inspector stays open.
    fireEvent.keyDown(dialog, { key: 'Escape' });
    expect(screen.queryByRole('alertdialog')).not.toBeInTheDocument();
    expect(screen.getByTestId('inspector')).toBeInTheDocument();
    expect(cancels).toBe(0);

    fireEvent.click(screen.getByRole('button', { name: 'Cancel run' }));
    fireEvent.click(within(await screen.findByRole('alertdialog')).getByRole('button', { name: 'Cancel run' }));
    expect(await screen.findByRole('status')).toHaveTextContent("Run cancelled. 3 tasks won't run.");
    expect(cancels).toBe(1);
    expect(screen.queryByRole('alertdialog')).not.toBeInTheDocument();
    // The graph keeps its stops and shows them cancelled once the run is refetched.
    expect(await screen.findByRole('button', { name: 'load:CANCELLED' })).toBeInTheDocument();
    await waitFor(() => {
      expect(screen.getByRole('button', { name: 'Cancel run' })).toBeDisabled();
    });
  });

  it('still confirms with a toast when the live stream reports the cancel before the answer', async () => {
    routes[`POST /api/runs/${RUN_ID}/cancel`] = async () => {
      // The run.state_changed event lands first and makes the run terminal on screen.
      currentClient.setQueryData<{ state: string }>(['run', RUN_ID], (run) => run && { ...run, state: 'CANCELLED' });
      await new Promise((resolve) => setTimeout(resolve, 50));
      return { body: { ...RUNNING_RUN, state: 'CANCELLED', finishedAt: '2026-12-08T13:01:00Z', tasks: [] } };
    };
    renderAt(`/runs/${RUN_ID}?task=transform`);
    fireEvent.click(await screen.findByRole('button', { name: 'Cancel run' }));
    fireEvent.click(within(await screen.findByRole('alertdialog')).getByRole('button', { name: 'Cancel run' }));
    expect(await screen.findByRole('status')).toHaveTextContent("Run cancelled. 3 tasks won't run.");
    expect(screen.queryByRole('alertdialog')).not.toBeInTheDocument();
  });

  it('explains a 409 when the run finished meanwhile', async () => {
    routes[`POST /api/runs/${RUN_ID}/cancel`] = () => {
      routes[`GET /api/runs/${RUN_ID}`] = () => ({ body: { ...RUNNING_RUN, state: 'SUCCEEDED', finishedAt: '2026-12-08T13:01:00Z' } });
      return { status: 409, type: 'application/problem+json', body: { type: 'urn:flowyard:problem:run-finished', title: 'Run already finished', status: 409 } };
    };
    renderAt(`/runs/${RUN_ID}?task=transform`);
    fireEvent.click(await screen.findByRole('button', { name: 'Cancel run' }));
    fireEvent.click(within(await screen.findByRole('alertdialog')).getByRole('button', { name: 'Cancel run' }));
    expect(await screen.findByRole('alert')).toHaveTextContent('This run had already finished, so there was nothing to cancel.');
    expect(screen.queryByRole('alertdialog')).not.toBeInTheDocument();
    await waitFor(() => {
      expect(screen.getByRole('button', { name: 'Cancel run' })).toBeDisabled();
    });
  });

  it('is disabled for a finished run', async () => {
    routes[`GET /api/runs/${RUN_ID}`] = baseRoutes[`GET /api/runs/${RUN_ID}`] ?? (() => ({ body: null }));
    renderAt(`/runs/${RUN_ID}`);
    expect(await screen.findByRole('button', { name: 'Cancel run' })).toBeDisabled();
  });
});

describe('task inspector', () => {
  it('reads input and output from GET /tasks/{id}, not from the run payload', async () => {
    routes[`GET /api/runs/${RUN_ID}`] = () => ({
      body: {
        ...RUNNING_RUN,
        state: 'SUCCEEDED',
        finishedAt: '2026-12-08T13:01:00Z',
        // C5: the run payload carries no input or output.
        tasks: RUNNING_RUN.tasks.map((t) => ({ ...t, state: 'SUCCEEDED', attempt: 1 })),
      },
    });
    let taskReads = 0;
    routes['GET /api/tasks/a2'] = () => {
      taskReads++;
      return {
        body: { ...RUNNING_RUN.tasks[1], state: 'SUCCEEDED', runId: RUN_ID, input: { millis: 400 }, output: { sleptMillis: 400 }, attempts: [{ attempt: 1, workerId: 'worker-1', outcome: 'SUCCEEDED' }] },
      };
    };
    renderAt(`/runs/${RUN_ID}?task=transform`);
    const inspector = await screen.findByTestId('inspector');
    expect(await within(inspector).findByText('{ "sleptMillis": 400 }')).toBeInTheDocument();
    expect(within(inspector).getByText('{ "millis": 400 }')).toBeInTheDocument();
    expect(taskReads).toBeGreaterThanOrEqual(1);
  });
});

describe('chaos', () => {
  const ENABLED = {
    enabled: true,
    workers: [
      { workerId: 'worker-1', lastSeen: '2026-12-08T13:00:30Z', busySlots: 1, incarnation: 'inc-1a' },
      { workerId: 'worker-2', lastSeen: '2026-12-08T13:00:30Z', busySlots: 0, incarnation: 'inc-2a' },
    ],
    stallInProgress: false,
  };

  beforeEach(() => {
    routes[`GET /api/runs/${RUN_ID}`] = () => ({ body: RUNNING_RUN });
    routes['GET /api/tasks/a2'] = () => ({ body: { ...RUNNING_RUN.tasks[1], runId: RUN_ID, attempts: [] } });
  });

  it('stays hidden when the API answers 404 for chaos', async () => {
    renderAt(`/runs/${RUN_ID}?task=transform`);
    expect(await screen.findByTestId('inspector')).toBeInTheDocument();
    await waitFor(() => {
      expect(fetchMock.mock.calls.some(([input]) => typeof input === 'string' && input.endsWith('/api/chaos'))).toBe(true);
    });
    expect(screen.queryByRole('region', { name: 'Chaos' })).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Kill worker' })).not.toBeInTheDocument();
  });

  it('kills the worker of the selected task only after confirmation and starts the timeline', async () => {
    routes['GET /api/chaos'] = () => ({ body: ENABLED });
    const kills: string[] = [];
    routes['POST /api/chaos/workers/worker-1/kill'] = () => {
      const call = fetchMock.mock.calls.findLast(([, init]) => init?.method === 'POST');
      kills.push(typeof call?.[0] === 'string' ? call[0] : '');
      return { status: 202, body: { id: 3, kind: 'worker.kill', target: 'worker-1', seconds: null, ts: new Date().toISOString() } };
    };
    renderAt(`/runs/${RUN_ID}?task=transform`);
    const panel = await screen.findByRole('region', { name: 'Chaos' });
    expect(within(panel).getByRole('combobox')).toHaveValue('worker-1');
    expect(within(panel).getByRole('option', { name: 'worker-1 · runs transform' })).toBeInTheDocument();
    expect(within(panel).getByText(/Nothing injected yet/)).toBeInTheDocument();

    fireEvent.click(within(panel).getByRole('button', { name: 'Kill worker' }));
    const dialog = await screen.findByRole('alertdialog', { name: 'Kill worker-1?' });
    expect(dialog).toHaveTextContent('like a kill -9');
    expect(dialog).toHaveTextContent('1 running task of this run (transform) keeps its lease until it runs out.');
    expect(within(dialog).getByRole('button', { name: 'Keep it running' })).toHaveFocus();
    expect(kills).toHaveLength(0);

    fireEvent.click(within(dialog).getByRole('button', { name: 'Kill worker' }));
    expect(await screen.findByRole('status')).toHaveTextContent('worker-1 was told to halt.');
    // The kill names the process the operator saw, so a restarted worker is not hit by mistake.
    expect(kills).toEqual(['/api/chaos/workers/worker-1/kill?incarnation=inc-1a']);
    const timeline = await within(panel).findByRole('list', { name: 'Recovery timeline' });
    expect(within(timeline).getByText('Worker killed')).toBeInTheDocument();
    expect(within(timeline).getByText('Lease runs out')).toBeInTheDocument();
  });

  it('keeps the dialog open with the wait time on 429', async () => {
    routes['GET /api/chaos'] = () => ({ body: ENABLED });
    routes['POST /api/chaos/database/stall'] = () => ({ status: 429, type: 'application/problem+json', body: { title: 'Too Many Requests', status: 429 } });
    renderAt(`/runs/${RUN_ID}?task=transform`);
    const panel = await screen.findByRole('region', { name: 'Chaos' });
    fireEvent.click(within(panel).getByRole('button', { name: 'Stall database 5 s' }));
    const dialog = await screen.findByRole('alertdialog', { name: 'Stall the database for 5 s?' });
    expect(dialog).toHaveTextContent('The task table is locked for 5 s.');
    fireEvent.click(within(dialog).getByRole('button', { name: 'Stall database' }));
    expect(await within(dialog).findByRole('alert')).toHaveTextContent('Too many chaos actions in a row.');
    expect(screen.getByRole('alertdialog')).toBeInTheDocument();
  });

  it('hides itself when chaos was switched off meanwhile', async () => {
    routes['GET /api/chaos'] = () => ({ body: ENABLED });
    routes['POST /api/chaos/workers/worker-1/kill'] = () => {
      routes['GET /api/chaos'] = () => ({ status: 404, type: 'application/problem+json', body: { title: 'Not Found', status: 404 } });
      return { status: 404, type: 'application/problem+json', body: { title: 'Not Found', status: 404 } };
    };
    renderAt(`/runs/${RUN_ID}?task=transform`);
    const panel = await screen.findByRole('region', { name: 'Chaos' });
    fireEvent.click(within(panel).getByRole('button', { name: 'Kill worker' }));
    fireEvent.click(within(await screen.findByRole('alertdialog')).getByRole('button', { name: 'Kill worker' }));
    expect(await screen.findByText('Chaos is switched off on this API, so nothing was done.')).toBeInTheDocument();
    await waitFor(() => {
      expect(screen.queryByRole('region', { name: 'Chaos' })).not.toBeInTheDocument();
    });
  });
});

describe('chaos, stalls and restarts', () => {
  beforeEach(() => {
    routes[`GET /api/runs/${RUN_ID}`] = () => ({ body: RUNNING_RUN });
    routes['GET /api/tasks/a2'] = () => ({ body: { ...RUNNING_RUN.tasks[1], runId: RUN_ID, attempts: [] } });
  });

  it('keeps the strip during a stall, pauses both actions and says the database is stalled', async () => {
    routes['GET /api/chaos'] = () => ({
      body: { enabled: true, stallInProgress: true, workers: [{ workerId: 'worker-1', lastSeen: '2026-12-08T13:00:30Z', busySlots: null, incarnation: 'inc-1a' }], events: [] },
    });
    renderAt(`/runs/${RUN_ID}?task=transform`);
    const panel = await screen.findByRole('region', { name: 'Chaos' });
    expect(within(panel).getByRole('status')).toHaveTextContent('Database stalled.');
    expect(within(panel).getByRole('button', { name: 'Kill worker' })).toBeDisabled();
    expect(within(panel).getByRole('button', { name: 'Stall database 5 s' })).toBeDisabled();
    expect(within(panel).queryByText(/Nothing injected yet/)).not.toBeInTheDocument();
  });

  it('says the worker restarted when the kill hits an old incarnation', async () => {
    routes['GET /api/chaos'] = () => ({
      body: { enabled: true, stallInProgress: false, workers: [{ workerId: 'worker-1', lastSeen: '2026-12-08T13:00:30Z', busySlots: 1, incarnation: 'inc-1a' }], events: [] },
    });
    routes['POST /api/chaos/workers/worker-1/kill'] = () => {
      routes['GET /api/chaos'] = () => ({
        body: { enabled: true, stallInProgress: false, workers: [{ workerId: 'worker-1', lastSeen: '2026-12-08T13:00:40Z', busySlots: 0, incarnation: 'inc-1b' }], events: [] },
      });
      return { status: 404, type: 'application/problem+json', body: { title: 'Not Found', status: 404 } };
    };
    renderAt(`/runs/${RUN_ID}?task=transform`);
    const panel = await screen.findByRole('region', { name: 'Chaos' });
    fireEvent.click(within(panel).getByRole('button', { name: 'Kill worker' }));
    fireEvent.click(within(await screen.findByRole('alertdialog')).getByRole('button', { name: 'Kill worker' }));
    expect(await screen.findByText(/worker-1 restarted since you picked it \(a new incarnation\)/)).toBeInTheDocument();
    expect(screen.getByRole('region', { name: 'Chaos' })).toBeInTheDocument();
  });
});

describe('chaos, worker gone', () => {
  it('says the worker is gone when the API still has chaos on', async () => {
    routes[`GET /api/runs/${RUN_ID}`] = () => ({ body: RUNNING_RUN });
    routes['GET /api/tasks/a2'] = () => ({ body: { ...RUNNING_RUN.tasks[1], runId: RUN_ID, attempts: [] } });
    routes['GET /api/chaos'] = () => ({ body: { enabled: true, workers: [{ workerId: 'worker-1', lastSeen: '2026-12-08T13:00:30Z', busySlots: 1 }], events: [] } });
    routes['POST /api/chaos/workers/worker-1/kill'] = () => ({ status: 404, type: 'application/problem+json', body: { title: 'Not Found', status: 404 } });
    renderAt(`/runs/${RUN_ID}?task=transform`);
    const panel = await screen.findByRole('region', { name: 'Chaos' });
    fireEvent.click(within(panel).getByRole('button', { name: 'Kill worker' }));
    fireEvent.click(within(await screen.findByRole('alertdialog')).getByRole('button', { name: 'Kill worker' }));
    expect(await screen.findByText('worker-1 is no longer live, so there was nothing to kill. Pick another worker.')).toBeInTheDocument();
    expect(screen.getByRole('region', { name: 'Chaos' })).toBeInTheDocument();
  });
});

describe('internals', () => {
  it('is in the top bar and shows the claim plan with its verdict', async () => {
    routes['GET /api/internals/claim-plan'] = () => ({
      body: {
        query: 'SELECT id FROM task_instance LIMIT 1 FOR UPDATE SKIP LOCKED',
        usesPartialIndex: true,
        partialIndexes: ['ix_task_instance_ready'],
        indexesUsed: ['ix_task_instance_ready'],
        readyCount: 42,
        plan: { Plan: { 'Node Type': 'Limit', Plans: [{ 'Node Type': 'Index Scan', 'Relation Name': 'task_instance', 'Index Name': 'ix_task_instance_ready' }] }, 'Execution Time': 0.05 },
        executionTimeMs: 0.05,
        capturedAt: '2026-12-08T13:00:00Z',
      },
    });
    renderAt('/runs');
    fireEvent.click(within(screen.getByRole('navigation', { name: 'Primary' })).getByRole('link', { name: 'Internals' }));
    expect(await screen.findByRole('heading', { level: 1, name: 'Is the claim using the index?' })).toBeInTheDocument();
    expect(await screen.findByTestId('partial-index-badge')).toHaveTextContent('Uses partial index ix_task_instance_ready');
    expect(screen.getByTestId('stat-ready')).toHaveTextContent('42');
  });

  it('explains a failure and offers to try again', async () => {
    routes['GET /api/internals/claim-plan'] = () => ({ status: 500, type: 'application/problem+json', body: { title: 'Internal Server Error', status: 500, detail: 'explain failed' } });
    renderAt('/internals');
    const alert = await screen.findByRole('alert');
    expect(alert).toHaveTextContent("The plan didn't load.");
    expect(alert).toHaveTextContent('explain failed');
    expect(within(alert).getByRole('button', { name: 'Try again' })).toBeInTheDocument();
  });
});
