import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter, RouterProvider, createMemoryRouter, useLocation } from 'react-router';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { App } from '../../App';
import { clearToken, storeToken } from '../../auth/token';
import { Toaster } from '../../components/Toaster';
import { entries, page, RUN, runBody } from '../../test/replayRun';

// React Flow measures the DOM, which jsdom cannot do: the stub lists what the graph was given.
vi.mock('../dag/DagView', () => ({
  DagView: ({
    tasks,
    highlighted,
    plan,
    onSelect,
  }: {
    tasks: { key: string; state: string; copiedFrom?: unknown }[];
    highlighted?: ReadonlySet<string>;
    plan?: ReadonlyMap<string, string>;
    onSelect: (key: string) => void;
  }) => (
    <div aria-label="Graph stub">
      {tasks.map((t) => (
        <button
          key={t.key}
          type="button"
          data-task-key={t.key}
          data-changed={highlighted?.has(t.key) ? 'true' : undefined}
          data-copied={t.copiedFrom ? 'true' : undefined}
          data-plan={plan?.get(t.key)}
          onClick={() => {
            onSelect(t.key);
          }}
        >{`${t.key}:${t.state}`}</button>
      ))}
    </div>
  ),
}));

type Answer = { status?: number; body: unknown; raw?: string; headers?: Record<string, string> };
type Route = (url: URL, init?: RequestInit) => Answer;

const NEW_RUN = '9d2e4100-0000-4000-8000-000000000002';
let routes: Record<string, Route>;
const posts: { url: string; key: string | null; body: unknown; raw: string }[] = [];

const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
  const url = new URL(typeof input === 'string' ? input : input instanceof URL ? input.href : input.url, 'http://localhost');
  const route = routes[`${init?.method ?? 'GET'} ${url.pathname}`];
  if (init?.method === 'POST') {
    const raw = typeof init.body === 'string' ? init.body : 'null';
    posts.push({ url: url.pathname, key: new Headers(init.headers).get('Idempotency-Key'), body: JSON.parse(raw) as unknown, raw });
  }
  if (!route) return new Response(JSON.stringify({ title: 'Not found', status: 404 }), { status: 404, headers: { 'Content-Type': 'application/problem+json' } });
  await Promise.resolve();
  const { status = 200, body, raw, headers = {} } = route(url, init);
  return new Response(raw ?? JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json', ...headers } });
});

function LocationProbe() {
  const location = useLocation();
  return <span hidden data-testid="location">{`${location.pathname}${location.search}`}</span>;
}

function renderAt(path: string) {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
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

const location = () => screen.getByTestId('location').textContent;

/** The app as main.tsx mounts it: on a data router. */
function renderOnDataRouter(path: string) {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const router = createMemoryRouter(
    [
      {
        path: '*',
        element: (
          <Toaster>
            <App />
            <LocationProbe />
          </Toaster>
        ),
      },
    ],
    { initialEntries: [path] },
  );
  render(
    <QueryClientProvider client={client}>
      <RouterProvider router={router} />
    </QueryClientProvider>,
  );
  return router;
}

const failedRun = () =>
  runBody({
    state: 'FAILED',
    tasks: [
      { id: 'a1', key: 'list', handler: 'echo', state: 'SUCCEEDED', attempt: 1, maxAttempts: 1 },
      { id: 'b1', key: 'resize[0]', handler: 'fail', state: 'DEAD', attempt: 2, maxAttempts: 2, fanOut: { key: 'resize', index: 0 } },
      { id: 'c1', key: 'collect', handler: 'collect', state: 'UPSTREAM_FAILED', attempt: 0, maxAttempts: 1 },
    ],
    edges: [
      { parent: 'list', child: 'resize[0]' },
      { parent: 'resize[0]', child: 'collect' },
    ],
  });

const preview = {
  sourceRunId: RUN,
  sourceState: 'FAILED',
  allowed: true,
  reason: null,
  fromTask: { taskId: 'c1', key: 'collect', fanOut: null },
  workflow: { id: 'w1', name: 'thumbnails', version: 1, latestVersion: 2 },
  paramsNote: "outputs of copied tasks were computed with the source run's params",
  counts: { COPY: 1, RERUN: 1, RUN: 1, DROP: 0 },
  size: { tasks: 3, edges: 2, maxRunTasks: 10000, maxEdges: 50000 },
  tasks: [
    { key: 'list', sourceTaskId: 'a1', sourceState: 'SUCCEEDED', plan: 'COPY', initialState: 'SUCCEEDED' },
    { key: 'resize[0]', sourceTaskId: 'b1', sourceState: 'DEAD', plan: 'RUN', initialState: 'READY' },
    { key: 'collect', sourceTaskId: 'c1', sourceState: 'UPSTREAM_FAILED', plan: 'RERUN', initialState: 'PENDING' },
  ],
};

beforeEach(() => {
  posts.length = 0;
  routes = {
    [`GET /api/runs/${RUN}`]: () => ({ body: runBody() }),
    [`GET /api/runs/${RUN}/history`]: (url) => ({ body: page({ afterSeq: Number(url.searchParams.get('afterSeq') ?? 0) }) }),
    'GET /api/runs': () => ({ body: { items: [], page: 0, size: 50, total: 0 } }),
    'GET /api/workflows': () => ({ body: { items: [] } }),
    'GET /api/dlq': () => ({ body: { items: [], page: 0, size: 100, total: 0 } }),
  };
  vi.stubGlobal('fetch', fetchMock);
  storeToken('flowyard-test-token-0123456789');
});

afterEach(() => {
  vi.unstubAllGlobals();
  fetchMock.mockClear();
  clearToken();
  localStorage.clear();
});

describe('replay', () => {
  it('opens a deep link at its position: graph, readout and slider as of change 8', async () => {
    renderAt(`/runs/${RUN}?replay=8`);
    const slider = await screen.findByRole('slider', { name: 'Change' });
    expect(slider).toHaveAttribute('aria-valuenow', '8');
    expect(slider).toHaveAttribute('aria-valuemax', '15');
    expect(slider).toHaveAttribute('aria-valuetext', 'change 8 of 15, resize[1] READY');
    const graph = screen.getByLabelText('Graph stub');
    expect(within(graph).getByText('resize[1]:READY')).toHaveAttribute('data-changed', 'true');
    expect(within(graph).getByText('resize[2]:RUNNING')).not.toHaveAttribute('data-changed');
    expect(within(graph).getByText('collect:PENDING')).toBeInTheDocument();
    expect(screen.getByTestId('replay-outcome')).toHaveTextContent('Attempt 1 by worker-2 failed: HANDLER_ERROR, retry scheduled');
    expect(screen.getByTestId('replay-error')).toHaveTextContent('zero width');
    expect(screen.getByTestId('replay-headline')).toHaveTextContent('resize[1] failed attempt 1');
    expect(screen.getByText('Changes in order, not a time axis')).toBeInTheDocument();
  });

  it('steps with the keyboard and keeps the position in the address', async () => {
    renderAt(`/runs/${RUN}?replay=8`);
    const slider = await screen.findByRole('slider', { name: 'Change' });
    fireEvent.keyDown(slider, { key: 'ArrowRight' });
    expect(slider).toHaveAttribute('aria-valuenow', '9');
    fireEvent.keyDown(slider, { key: 'Home' });
    expect(slider).toHaveAttribute('aria-valuenow', '1');
    const graph = screen.getByLabelText('Graph stub');
    expect(within(graph).getAllByRole('button').map((b) => b.textContent)).toEqual(['list:READY', 'collect:PENDING', 'publish:PENDING']);
    await waitFor(() => {
      expect(location()).toContain('replay=1');
    });
    fireEvent.keyDown(slider, { key: 'End' });
    expect(slider).toHaveAttribute('aria-valuenow', '15');
    expect(screen.getByTestId('replay-run-state')).toHaveAttribute('data-state', 'SUCCEEDED');
  });

  it('keeps a task picked on the graph selected (the address is written only when the position moves)', async () => {
    const router = renderOnDataRouter(`/runs/${RUN}?replay=8`);
    await screen.findByRole('slider', { name: 'Change' });
    let navigations = 0;
    router.subscribe(() => {
      navigations += 1;
    });
    const before = fetchMock.mock.calls.length;
    fireEvent.click(within(screen.getByLabelText('Graph stub')).getByText('collect:PENDING'));
    expect(await screen.findByTestId('replay-task')).toHaveTextContent('collect');
    await new Promise((r) => setTimeout(r, 300));
    expect(screen.getByTestId('replay-task')).toHaveTextContent('collect');
    expect(location()).toContain('task=collect');
    expect(location()).toContain('replay=8');
    expect(screen.getByRole('button', { name: 'Re-run from here' })).toBeEnabled();
    expect(fetchMock.mock.calls.length - before).toBeLessThan(10);
    expect(navigations).toBeLessThan(5);
  });

  it('[ and ] move between the changes of the selected task', async () => {
    renderAt(`/runs/${RUN}?replay=8&task=${encodeURIComponent('resize[1]')}`);
    const slider = await screen.findByRole('slider', { name: 'Change' });
    expect(await screen.findByTestId('replay-task')).toHaveTextContent('As of change 8');
    fireEvent.keyDown(slider, { key: ']' });
    expect(slider).toHaveAttribute('aria-valuenow', '10');
    fireEvent.keyDown(slider, { key: '[' });
    fireEvent.keyDown(slider, { key: '[' });
    expect(slider).toHaveAttribute('aria-valuenow', '5');
  });

  it('plays at 50x to the end and stops there', async () => {
    renderAt(`/runs/${RUN}?replay=1`);
    const slider = await screen.findByRole('slider', { name: 'Change' });
    fireEvent.click(screen.getByRole('button', { name: '50×' }));
    fireEvent.click(screen.getByRole('button', { name: 'Play' }));
    await waitFor(
      () => {
        expect(slider).toHaveAttribute('aria-valuenow', '15');
      },
      { timeout: 4000 },
    );
    await waitFor(() => {
      expect(screen.getByRole('button', { name: 'Play' })).toBeInTheDocument();
    });
    expect(within(screen.getByLabelText('Graph stub')).getAllByRole('button').every((b) => b.textContent.endsWith(':SUCCEEDED'))).toBe(true);
  });

  it('a live run opens at live and follows new changes without a reload', async () => {
    let upTo = 5;
    routes[`GET /api/runs/${RUN}`] = () => ({ body: runBody({ state: 'RUNNING', finishedAt: null }) });
    routes[`GET /api/runs/${RUN}/history`] = (url) => ({
      body: page({ afterSeq: Number(url.searchParams.get('afterSeq')), all: entries().slice(0, upTo), complete: false }),
    });
    renderAt(`/runs/${RUN}?replay=`);
    const slider = await screen.findByRole('slider', { name: 'Change' });
    expect(screen.getByTestId('replay-at-live')).toBeInTheDocument();
    expect(slider).toHaveAttribute('aria-valuenow', '4');
    upTo = 19;
    await waitFor(
      () => {
        expect(slider).toHaveAttribute('aria-valuenow', '15');
      },
      { timeout: 4000 },
    );
    fireEvent.keyDown(slider, { key: 'ArrowLeft' });
    expect(screen.queryByTestId('replay-at-live')).toBeNull();
  });

  it('lists a history whose start was removed by retention', async () => {
    routes[`GET /api/runs/${RUN}`] = () => ({ body: runBody({ history: { recorded: true, replayable: false, firstSeq: 10, lastSeq: 19, lastTx: 15, truncatedAfterSeq: null } }) });
    routes[`GET /api/runs/${RUN}/history`] = (url) => ({
      body: page({ afterSeq: Number(url.searchParams.get('afterSeq')), all: entries().filter((e) => Number(e.seq) >= 10), firstSeq: 10 }),
    });
    renderAt(`/runs/${RUN}?replay=4`);
    expect(await screen.findByTestId('history-pruned')).toHaveTextContent('Entries 1 to 9 were removed by retention.');
    expect(screen.queryByRole('slider')).toBeNull();
    expect(screen.getByRole('button', { name: 'History' })).toHaveAttribute('aria-pressed', 'true');
  });

  it('says when a run has no history, and offers no Replay on its live page', async () => {
    routes[`GET /api/runs/${RUN}`] = () => ({ body: runBody({ history: { recorded: false, replayable: false, firstSeq: 0, lastSeq: 0, lastTx: 0, truncatedAfterSeq: null } }) });
    routes[`GET /api/runs/${RUN}/history`] = () => ({ body: page({ all: [], recorded: false }) });
    renderAt(`/runs/${RUN}?replay=3`);
    expect(await screen.findByTestId('history-unrecorded')).toHaveTextContent('No history recorded for this run');
    fireEvent.click(screen.getByRole('button', { name: 'Live' }));
    await waitFor(() => {
      expect(screen.queryByRole('group', { name: 'Run view' })).toBeNull();
    });
  });

  it('shows a failed page of the first load instead of the loading screen', async () => {
    routes[`GET /api/runs/${RUN}/history`] = (url) => {
      const afterSeq = Number(url.searchParams.get('afterSeq') ?? 0);
      if (afterSeq > 0) return { status: 400, body: { title: 'Bad request', status: 400, detail: 'limit out of range' } };
      return { body: page({ afterSeq, limit: 5 }) };
    };
    renderAt(`/runs/${RUN}?replay=3`);
    expect(await screen.findByText("The run's history didn't load.")).toBeInTheDocument();
    expect(screen.queryByTestId('replay-loading')).toBeNull();
  });

  it('switches from the live view to Replay', async () => {
    renderAt(`/runs/${RUN}`);
    fireEvent.click(await screen.findByRole('button', { name: 'Replay' }));
    expect(await screen.findByRole('slider', { name: 'Change' })).toHaveAttribute('aria-valuenow', '15');
    expect(location()).toContain('replay=');
  });
});

describe('re-run from here', () => {
  beforeEach(() => {
    routes[`GET /api/runs/${RUN}`] = () => ({ body: failedRun() });
    routes[`GET /api/runs/${RUN}/rerun-preview`] = () => ({ body: preview });
    routes[`POST /api/runs/${RUN}/rerun`] = () => ({
      status: 201,
      body: {
        run: { ...failedRun(), id: NEW_RUN, state: 'RUNNING', rerun: { sourceRunId: RUN, fromTaskKey: 'collect', fromTaskId: 'c1', copied: 1, rerun: 1, run: 1, dropped: 0, createdAt: '2026-12-09T10:20:01.400Z' } },
        rerun: { sourceRunId: RUN, fromTaskKey: 'collect', fromTaskId: 'c1', copied: 1, rerun: 1, run: 1, dropped: 0, createdAt: '2026-12-09T10:20:01.400Z' },
        duplicate: false,
      },
    });
    routes[`GET /api/runs/${NEW_RUN}`] = () => ({
      body: {
        ...failedRun(),
        id: NEW_RUN,
        state: 'RUNNING',
        tasks: [
          { id: 'n1', key: 'list', handler: 'echo', state: 'SUCCEEDED', attempt: 0, maxAttempts: 1, copiedFrom: { runId: RUN, taskId: 'a1' } },
          { id: 'n2', key: 'resize[0]', handler: 'fail', state: 'RUNNING', attempt: 1, maxAttempts: 2, fanOut: { key: 'resize', index: 0 } },
          { id: 'n3', key: 'collect', handler: 'collect', state: 'PENDING', attempt: 0, maxAttempts: 1 },
        ],
        rerun: { sourceRunId: RUN, fromTaskKey: 'collect', fromTaskId: 'c1', copied: 1, rerun: 1, run: 1, dropped: 0, createdAt: '2026-12-09T10:20:01.400Z' },
      },
    });
  });

  it('shows the plan, sends one key for a double submit and opens the new run with copied tasks marked', async () => {
    renderAt(`/runs/${RUN}?task=collect`);
    fireEvent.click(await screen.findByRole('button', { name: 'Re-run from here' }));
    const dialog = await screen.findByTestId('rerun-dialog');
    await within(dialog).findByTestId('rerun-counts');
    expect(within(dialog).getByTestId('rerun-group-COPY')).toHaveTextContent('list');
    expect(within(dialog).getByTestId('rerun-group-RUN')).toHaveTextContent('resize[0] was dead');
    expect(within(dialog).getByTestId('rerun-group-RERUN')).toHaveTextContent('collect');
    expect(within(dialog).getByTestId('rerun-group-DROP')).toHaveTextContent('none');
    expect(within(dialog).getByText('latest is version 2, not used')).toBeInTheDocument();
    expect(within(within(dialog).getByLabelText('Graph stub')).getByText('list:SUCCEEDED')).toHaveAttribute('data-plan', 'COPY');
    expect(within(dialog).queryByTestId('rerun-params-note')).toBeNull();

    const submit = within(dialog).getByTestId('rerun-submit');
    fireEvent.click(submit);
    fireEvent.click(submit);
    await waitFor(() => {
      expect(location()).toBe(`/runs/${NEW_RUN}`);
    });
    expect(posts.length).toBeGreaterThanOrEqual(1);
    expect(new Set(posts.map((p) => p.key)).size).toBe(1);
    expect(posts[0]?.key).toMatch(/.{8,}/);
    expect(posts[0]?.body).toEqual({ fromTask: 'collect' });
    expect(await screen.findByTestId('rerun-of')).toHaveTextContent('Re-run of Run 6f0c1a from collect');
    expect(within(screen.getByLabelText('Graph stub')).getByText('list:SUCCEEDED')).toHaveAttribute('data-copied', 'true');
  });

  it('notes copied outputs when params change and sends them', async () => {
    renderAt(`/runs/${RUN}?task=collect`);
    fireEvent.click(await screen.findByRole('button', { name: 'Re-run from here' }));
    const dialog = await screen.findByTestId('rerun-dialog');
    await within(dialog).findByTestId('rerun-counts');
    fireEvent.change(within(dialog).getByLabelText('Params'), { target: { value: '{"bucket":"retry"}' } });
    expect(within(dialog).getByTestId('rerun-params-note')).toHaveTextContent("Outputs of copied tasks were computed with the source run's params.");
    fireEvent.click(within(dialog).getByTestId('rerun-submit'));
    await waitFor(() => {
      expect(posts[0]?.body).toEqual({ fromTask: 'collect', params: { bucket: 'retry' } });
    });
  });

  it('keeps exact numbers of the source params when another field is edited', async () => {
    const raw = JSON.stringify(failedRun()).replace('"params":{"bucket":"in"}', '"params":{"bucket":"in","seed":9007199254740993,"ratio":1.10}');
    routes[`GET /api/runs/${RUN}`] = () => ({ body: null, raw });
    renderAt(`/runs/${RUN}?task=collect`);
    fireEvent.click(await screen.findByRole('button', { name: 'Re-run from here' }));
    const dialog = await screen.findByTestId('rerun-dialog');
    await within(dialog).findByTestId('rerun-counts');
    const editor = within(dialog).getByLabelText('Params');
    await waitFor(() => {
      expect(editor).toHaveValue('{\n  "bucket": "in",\n  "seed": 9007199254740993,\n  "ratio": 1.10\n}');
    });
    fireEvent.change(editor, { target: { value: (editor as HTMLTextAreaElement).value.replace('"in"', '"retry"') } });
    fireEvent.click(within(dialog).getByTestId('rerun-submit'));
    await waitFor(() => {
      expect(posts[0]?.raw).toBe('{"fromTask":"collect","params":{\n  "bucket": "retry",\n  "seed": 9007199254740993,\n  "ratio": 1.10\n}}');
    });
  });

  it('shows errors in the dialog', async () => {
    routes[`POST /api/runs/${RUN}/rerun`] = () => ({ status: 409, body: { title: 'Conflict', status: 409, detail: 'source run is not at rest' } });
    renderAt(`/runs/${RUN}?task=collect`);
    fireEvent.click(await screen.findByRole('button', { name: 'Re-run from here' }));
    const dialog = await screen.findByTestId('rerun-dialog');
    await within(dialog).findByTestId('rerun-counts');
    fireEvent.click(within(dialog).getByTestId('rerun-submit'));
    expect(await within(dialog).findByTestId('rerun-error')).toHaveTextContent('source run is not at rest');
  });

  it('is disabled with the reason while tasks of a failed run still run', async () => {
    routes[`GET /api/runs/${RUN}`] = () => ({
      body: { ...failedRun(), tasks: [...(failedRun().tasks as object[]), { id: 'z1', key: 'side', handler: 'sleep', state: 'RUNNING', attempt: 1, maxAttempts: 1 }] },
    });
    renderAt(`/runs/${RUN}?task=collect`);
    expect(await screen.findByRole('button', { name: 'Re-run from here' })).toBeDisabled();
    expect(screen.getByTestId('rerun-disabled-reason')).toHaveTextContent('1 task of this failed run is still running.');
  });

  it('lists the re-runs of a source run', async () => {
    routes[`GET /api/runs/${RUN}`] = () => ({ body: { ...failedRun(), reruns: [{ runId: NEW_RUN, fromTaskKey: 'collect', state: 'RUNNING', createdAt: '2026-12-09T10:20:01.400Z' }] } });
    renderAt(`/runs/${RUN}`);
    const list = await screen.findByTestId('reruns');
    expect(within(list).getByRole('link', { name: 'Run 9d2e41' })).toHaveAttribute('href', `/runs/${NEW_RUN}`);
  });
});
