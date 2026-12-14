import { QueryClient, QueryClientProvider, focusManager, onlineManager } from '@tanstack/react-query';
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { RouterProvider, createMemoryRouter, useLocation } from 'react-router';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { WORKERS_POLL_MS, WORKERS_RETRY_MS } from '../../api/workers';
import type { RunDetail } from '../../api/types';
import { WorkersPage } from '../../pages/WorkersPage';
import { TaskInspector } from '../run/TaskInspector';
import { findWorker, involvedWorkersLabel, workerKindText } from './label';

const READ_AT = Date.now();
const before = (seconds: number) => new Date(READ_AT - seconds * 1000).toISOString();

const HANDLERS = ['collect', 'echo', 'sleep'];

/** A row as GET /workers sends it: a live worker of 8 slots with 3 tasks, up for 3 h 12 min, heard 4 s ago. */
const worker = (workerId: string, over: Record<string, unknown> = {}) => ({
  workerId,
  connection: workerId.includes(':') ? 'worker-api' : 'database',
  kind: workerId.includes(':') ? 'go' : 'java',
  version: '0.13.0',
  credential: workerId.includes(':') ? workerId.split(':')[0] : null,
  state: 'live',
  duplicateId: false,
  concurrency: 8,
  runningTasks: 3,
  handlers: HANDLERS,
  handlerCount: 3,
  startedAt: before(11_520),
  lastSeenAt: before(4),
  lastSeenAgoMillis: 4000,
  expiresAfterMillis: 30_000,
  endedAt: null,
  ...over,
});

const lost = (workerId: string, over: Record<string, unknown> = {}) => worker(workerId, { state: 'lost', lastSeenAgoMillis: 72_000, runningTasks: 2, ...over });
const ended = (workerId: string) => worker(workerId, { state: 'ended', endedAt: before(246), runningTasks: 0 });
const unregistered = (workerId: string) => ({
  workerId,
  connection: 'database',
  kind: null,
  version: null,
  credential: null,
  state: 'unregistered',
  duplicateId: false,
  concurrency: null,
  runningTasks: 2,
  handlers: null,
  handlerCount: null,
  startedAt: null,
  lastSeenAt: null,
  lastSeenAgoMillis: null,
  expiresAfterMillis: null,
  endedAt: null,
});

type Answer = { status: number; body: unknown } | 'down' | 'never';
const MISSING: Answer = { status: 404, body: { status: 404 } };
let answer: Answer;
let reads = 0;

const list = (workers: unknown[], truncated = false): Answer => ({ status: 200, body: { sampledAt: new Date(READ_AT).toISOString(), truncated, workers } });

beforeEach(() => {
  reads = 0;
  // Only the clock and the poll are faked: the waits of the tests run on real time.
  vi.useFakeTimers({ toFake: ['Date', 'setInterval', 'clearInterval'], now: READ_AT });
  vi.stubGlobal(
    'fetch',
    vi.fn((input: RequestInfo | URL) => {
      const path = typeof input === 'string' ? input : input instanceof URL ? input.href : input.url;
      const given: Answer = path.endsWith('/workers') ? answer : { status: 404, body: { status: 404 } };
      if (path.endsWith('/workers')) reads += 1;
      if (given === 'never') return new Promise<Response>(() => undefined);
      if (given === 'down') return Promise.reject(new TypeError('Failed to fetch'));
      return Promise.resolve(new Response(JSON.stringify(given.body), { status: given.status, headers: { 'Content-Type': 'application/json' } }));
    }),
  );
});

afterEach(() => {
  vi.useRealTimers();
  vi.unstubAllGlobals();
});

function Where() {
  return <output data-testid="where">{useLocation().search}</output>;
}

function renderPage(given: Answer, path = '/workers') {
  answer = given;
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const router = createMemoryRouter(
    [
      {
        path: '*',
        element: (
          <>
            <WorkersPage />
            <Where />
          </>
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
  return { router };
}

/** Lets the clock run, and the next polls with it. */
const pass = (millis: number) =>
  act(async () => {
    await vi.advanceTimersByTimeAsync(millis);
  });

const row = (workerId: string, nth = 0) => {
  const found = document.querySelectorAll<HTMLElement>(`tr[data-worker-id="${workerId}"]`)[nth];
  if (!found) throw new Error(`no row of ${workerId}`);
  return found;
};
const cells = (workerId: string, nth = 0) => [...row(workerId, nth).querySelectorAll('td')].map((td) => td.textContent);
const ids = () => [...document.querySelectorAll('tr[data-worker-id]')].map((tr) => tr.getAttribute('data-worker-id'));
const filters = () => within(screen.getByRole('group', { name: 'Filter by state' })).getAllByRole('button').map((b) => b.textContent);
const headline = () => screen.findByTestId('slots-headline');

describe('the states of the Workers view', () => {
  it('loading: a skeleton, and no numbers', async () => {
    renderPage('never');
    expect(await screen.findByLabelText('Loading workers')).toHaveAttribute('aria-busy', 'true');
    expect(screen.getByRole('heading', { level: 1, name: 'Workers' })).toBeInTheDocument();
    expect(screen.queryByTestId('stat-live')).toBeNull();
  });

  it('unsupported: says so on 404, asks again once a minute, and shows the list after an upgrade', async () => {
    renderPage(MISSING);
    expect(await screen.findByRole('heading', { name: "This API can't list workers." })).toBeInTheDocument();
    expect(screen.getByRole('link', { name: 'Open runs' })).toHaveAttribute('href', '/runs');
    expect(screen.queryByTestId('stat-live')).toBeNull();
    await pass(3 * WORKERS_POLL_MS);
    expect(reads).toBe(1);
    answer = list([worker('a')]);
    await pass(WORKERS_RETRY_MS);
    expect(await headline()).toHaveTextContent('Room for 5 more tasks.');
  });

  it('a 404 beside a good list: an older replica answered, so the list stays, until the endpoint is gone for a minute', async () => {
    renderPage(list([worker('a')]));
    await headline();
    answer = MISSING;
    await pass(WORKERS_POLL_MS);
    expect(await screen.findByTestId('workers-stale')).toHaveTextContent("The API replica that answered can't list workers");
    expect(ids()).toEqual(['a']);
    answer = list([worker('a'), worker('b')]);
    await pass(WORKERS_POLL_MS);
    await waitFor(() => {
      expect(ids()).toEqual(['a', 'b']);
    });
    expect(screen.queryByTestId('workers-stale')).toBeNull();
    answer = MISSING;
    for (let i = 0; i < WORKERS_RETRY_MS / WORKERS_POLL_MS; i++) await pass(WORKERS_POLL_MS);
    expect(await screen.findByRole('heading', { name: "This API can't list workers." })).toBeInTheDocument();
  });

  it('a read that hangs: the list turns old after three polls, without an error', async () => {
    renderPage(list([worker('a')]));
    expect(await headline()).toHaveTextContent('Room for 5 more tasks.');
    answer = 'never';
    await pass(3 * WORKERS_POLL_MS);
    expect(screen.queryByTestId('workers-stale')).toBeNull();
    await pass(1000);
    expect(screen.getByTestId('workers-stale')).toHaveTextContent('No newer answer has come in. Showing the workers as of');
    expect(await headline()).toHaveTextContent('16 s ago there was room for 5 more tasks.');
    expect(screen.getByTestId('worker-slots')).toHaveClass('stage--stale');
  });

  it('a browser that says it is offline: the polls go on, and show that they fail', async () => {
    renderPage(list([worker('a')]));
    await headline();
    answer = 'down';
    act(() => {
      onlineManager.setOnline(false);
    });
    try {
      await pass(WORKERS_POLL_MS);
      expect(reads).toBe(2);
      expect(await screen.findByTestId('workers-stale')).toHaveTextContent("Couldn't reach the API.");
    } finally {
      onlineManager.setOnline(true);
    }
  });

  it('a tab that comes back: reads at once', async () => {
    renderPage(list([worker('a')]));
    await headline();
    act(() => {
      focusManager.setFocused(false);
    });
    try {
      await pass(4 * WORKERS_POLL_MS);
      expect(reads).toBe(1);
      expect(screen.getByTestId('workers-stale')).toBeInTheDocument();
      act(() => {
        focusManager.setFocused(true);
      });
      await waitFor(() => {
        expect(reads).toBe(2);
      });
      await waitFor(() => {
        expect(screen.queryByTestId('workers-stale')).toBeNull();
      });
    } finally {
      focusManager.setFocused(undefined);
    }
  });

  it('an answer that is no list: an error, not "No workers yet."', async () => {
    renderPage({ status: 200, body: {} });
    expect(await screen.findByRole('alert')).toHaveTextContent('The API answered without a list of workers.');
    expect(screen.queryByText('No workers yet.')).toBeNull();
  });

  it('failed with nothing read: the error stays while the page keeps trying, then the list shows', async () => {
    renderPage('down');
    const card = await screen.findByRole('alert');
    expect(card).toHaveTextContent("Workers didn't load.");
    expect(card).toHaveTextContent("Couldn't reach the API.");
    answer = 'never';
    await pass(WORKERS_POLL_MS);
    expect(reads).toBe(2);
    expect(screen.getByRole('alert')).toBe(card);
    expect(card).toHaveTextContent("Couldn't reach the API.");
  });

  it('failed with nothing read: Try again reads again', async () => {
    renderPage({ status: 503, body: { status: 503, detail: 'the worker registry could not be read from the database' } });
    expect(await screen.findByRole('alert')).toHaveTextContent('the worker registry could not be read from the database');
    answer = list([worker('a')]);
    fireEvent.click(screen.getByRole('button', { name: 'Try again' }));
    expect(await headline()).toHaveTextContent('Room for 5 more tasks.');
  });

  it('failed with an older read kept: the list stays, speaks in the past and keeps ageing', async () => {
    renderPage(list([worker('a'), lost('b')]));
    expect(await headline()).toHaveTextContent('Room for 5 more tasks.');
    expect(screen.getByTestId('workers-read')).toHaveTextContent('Read 1 s ago');
    answer = 'down';
    await pass(48_000);
    const banner = await screen.findByTestId('workers-stale');
    expect(banner).toHaveAttribute('role', 'alert');
    expect(banner).toHaveTextContent(/Showing the workers as of \d\d:\d\d:\d\d; the page keeps trying\./);
    expect(await headline()).toHaveTextContent('48 s ago there was room for 5 more tasks.');
    expect(screen.getByTestId('stat-live')).toHaveTextContent('1live worker at the last read');
    expect(cells('b')[4]).toBe('2 min 00 s ago');
    // It recovers by itself.
    answer = list([worker('a')]);
    await pass(WORKERS_POLL_MS);
    await waitFor(() => {
      expect(screen.queryByTestId('workers-stale')).toBeNull();
    });
    expect(await headline()).toHaveTextContent('Room for 5 more tasks.');
  });

  it('no workers: says what to do', async () => {
    renderPage(list([]));
    expect(await screen.findByRole('heading', { name: 'No workers yet.' })).toBeInTheDocument();
    expect(screen.getByText('docker compose up -d worker')).toBeInTheDocument();
    expect(screen.queryByText(/Nothing can run/)).toBeNull();
    expect(screen.getByTestId('stat-live')).toHaveTextContent('0live workers');
    expect(screen.queryByTestId('stat-lost')).toBeNull();
    expect(screen.queryByTestId('worker-slots')).toBeNull();
  });

  it('only lost workers: no registered one is live, and the handlers have no count', async () => {
    renderPage(list([lost('a'), lost('b')]));
    expect(await headline()).toHaveTextContent('No registered worker is live.');
    expect(screen.getByTestId('worker-slots')).toHaveTextContent('Both went silent.');
    expect(screen.queryByTestId('stat-handlers')).toBeNull();
    expect(filters()).toEqual(['All2', 'Live0', 'Lost2']);
    const handlers = screen.getByTestId('worker-handlers');
    expect(handlers).toHaveTextContent('No live worker to check these on.');
    expect(within(handlers).getAllByRole('listitem').map((li) => li.textContent)).toEqual(HANDLERS);
  });

  it('a list: numbers, slots, rows in order and the handlers', async () => {
    renderPage(list([worker('go-10'), worker('go-2'), lost('compose:go-1'), ended('old-1')]));
    expect(await headline()).toHaveTextContent('Room for 10 more tasks.');
    expect(screen.getByRole('img', { name: '6 of 16 slots busy, 10 free; 8 more gone with lost workers' })).toBeInTheDocument();
    expect(screen.getByTestId('stat-live')).toHaveTextContent('2live workers');
    expect(screen.getByTestId('stat-lost')).toHaveTextContent('1lost');
    expect(screen.getByTestId('stat-handlers')).toHaveTextContent('3/3handlers on every worker');
    expect(screen.getByTestId('stat-handlers')).toHaveAttribute('href', '#handlers');
    expect(ids()).toEqual(['compose:go-1', 'go-2', 'go-10', 'old-1']);
    expect(filters()).toEqual(['All4', 'Live2', 'Lost1', 'Ended1']);
    expect(screen.getByText(/Showing 4 of 4\. Lost and ended workers leave after 15 minutes\./)).toBeInTheDocument();
    expect(screen.queryByRole('searchbox')).toBeNull();
    expect(screen.getByTestId('worker-handlers')).toHaveTextContent('Every live worker has all 3.');
  });

  it('a cut list: says what is left out and gives a lower bound', async () => {
    renderPage(list([worker('a')], true));
    expect(await screen.findByTestId('workers-truncated')).toHaveTextContent('The API lists at most 500 workers');
    expect(await headline()).toHaveTextContent('Room for at least 5 more tasks.');
    expect(screen.getByTestId('stat-live')).toHaveTextContent('1listed live worker');
    expect(screen.getByTestId('stat-handlers')).toHaveTextContent('handlers on every listed worker');
    expect(screen.getByTestId('worker-handlers')).toHaveTextContent('Every listed live worker has all 3.');
  });
});

describe('the rows', () => {
  it('a live worker: slots taken, time up and last word', async () => {
    renderPage(list([worker('a')]));
    await headline();
    const [who, state, slots, up, heard] = cells('a');
    expect(who).toContain('Java 0.13.0');
    expect(state).toBe('Live');
    expect(slots).toBe('3/8 slots busy');
    expect(up).toBe('3 h 12 min');
    expect(heard).toBe('4 s ago');
    expect(row('a').querySelectorAll('.strip i.s-running')).toHaveLength(3);
    expect(row('a').querySelectorAll('.strip i')).toHaveLength(8);
    await pass(3000);
    expect(cells('a')[4]).toBe('7 s ago');
  });

  it('a full worker, and one with more than 16 slots', async () => {
    renderPage(list([worker('a', { runningTasks: 9 }), worker('b', { concurrency: 32, runningTasks: 24 })]));
    await headline();
    expect(cells('a')[2]).toBe('9/8 slots busyall slots busy');
    expect(row('a').querySelectorAll('.strip i')).toHaveLength(8);
    expect(cells('b')[2]).toBe('24/32 slots busy');
    expect(row('b').querySelector('.bar > span')).toHaveStyle({ width: '75%' });
    expect(screen.getByRole('button', { name: 'Full, every slot busy, 1' })).toBeInTheDocument();
  });

  it('a lost worker: what becomes of its tasks', async () => {
    renderPage(list([lost('a'), lost('b', { runningTasks: 1 }), lost('c', { runningTasks: 0 }), lost('d', { runningTasks: null })]));
    await headline();
    expect(cells('a').slice(1)).toEqual(['Lost', '2 tasksheld until their leases end', '—unknown', '1 min 12 s ago']);
    expect(cells('b')[2]).toBe('1 taskheld until its lease ends');
    expect(cells('c')[2]).toBe('no tasks held');
    expect(cells('d')[2]).toBe('tasks not counted');
  });

  it('a worker that crashed twice under one id: one lost worker, its tasks told once', async () => {
    renderPage(list([lost('a'), lost('a', { startedAt: before(20_000), lastSeenAgoMillis: 300_000 })]));
    await headline();
    expect(screen.getByTestId('stat-lost')).toHaveTextContent('1lost');
    expect(screen.getByRole('img', { name: 'No slots on live workers; 8 gone with lost workers' })).toBeInTheDocument();
    expect(cells('a', 0)[2]).toBe('2 tasksheld until their leases end');
    expect(cells('a', 1)[2]).toBe('2 taskscounted with the newer process');
  });

  it('an ended worker that still holds tasks', async () => {
    const still = (id: string, runningTasks: number | null) => ({ ...ended(id), runningTasks });
    renderPage(list([still('a', 3), still('b', null), worker('c'), still('c', 3)]));
    await headline();
    expect(cells('a')[2]).toBe('3 tasksheld until their leases end');
    expect(cells('b')[2]).toBe('tasks not counted');
    expect(cells('c', 1)[2]).toBe('3 taskscounted with the live process');
  });

  it('an unregistered worker and an ended one', async () => {
    renderPage(list([unregistered('old-1'), ended('b')]));
    expect(await headline()).toHaveTextContent('Only unregistered workers are running tasks.');
    expect(cells('old-1').slice(1)).toEqual(['Unregistered', '2 tasksslots unknown', '—unknown', 'never']);
    expect(cells('old-1')[0]).toContain('never reported');
    expect(cells('b').slice(1)).toEqual(['Ended', 'no tasks', '—unknown', 'stopped 4 min 06 s ago']);
  });

  it('running tasks that were not counted', async () => {
    renderPage(list([worker('a', { runningTasks: null })]));
    expect(await headline()).toHaveTextContent('1 worker is live, load unknown.');
    expect(cells('a')[2]).toBe('?/8 slots busynot counted');
    expect(row('a').querySelector('.strip')).toBeNull();
  });

  it('two processes with one id: both rows, the tasks of both together', async () => {
    renderPage(list([worker('a', { duplicateId: true, runningTasks: 6 }), worker('a', { duplicateId: true, runningTasks: 6, startedAt: before(182) })]));
    expect(await headline()).toHaveTextContent('Room for 10 more tasks.');
    for (const nth of [0, 1]) {
      expect(cells('a', nth)[0]).toContain('Two processes use this id');
      expect(cells('a', nth)[2]).toBe('6 tasksboth processes together');
    }
  });

  it('a worker without a handler the others have', async () => {
    renderPage(list([worker('a'), worker('b', { handlers: ['echo', 'sleep'], handlerCount: 2 }), worker('c', { handlers: ['echo'], handlerCount: 1 })]));
    await headline();
    expect(cells('b')[0]).toContain('Lacks collect');
    expect(cells('c')[0]).toContain('Lacks 2 handlers: collect, sleep');
    expect(cells('a')[0]).not.toContain('Lacks');
  });

  it('a worker whose handlers were cut: how many more, and none of them called missing', async () => {
    renderPage(list([worker('a'), worker('b', { handlers: ['collect', 'echo'], handlerCount: 62 })]));
    await headline();
    expect(cells('b')[0]).toContain('2 handlers listed, +60 more');
    expect(cells('b')[0]).not.toContain('Lacks');
    const handlers = screen.getByTestId('worker-handlers');
    expect(handlers).toHaveTextContent('No gap among the names the API lists.');
    expect(handlers).toHaveTextContent('Not checked on 1 worker with more handlers than the API lists.');
    expect(handlers).toHaveTextContent('+60 more, which the API does not list.');
    expect(screen.getByTestId('stat-handlers')).toHaveTextContent('2/3');
  });
});

describe('the handlers card', () => {
  const handlerRow = (name: string) => screen.getByTestId('worker-handlers').querySelector(`[data-handler="${name}"]`);

  it('names the one worker or the two without a handler', async () => {
    renderPage(list([worker('a', { handlers: ['echo'], handlerCount: 1 }), worker('b', { handlers: ['sleep', 'echo'], handlerCount: 2 }), worker('c'), lost('d', { handlers: ['invoice.print'] })]));
    await headline();
    expect(screen.getByTestId('worker-handlers')).toHaveTextContent('3 of 4 are missing on 3 workers.');
    expect(handlerRow('invoice.print')).toHaveTextContent('on 0/3 live workersNo live worker has it, so every attempt on them fails.');
    expect(handlerRow('collect')).toHaveTextContent('1/3 live workersAttempts that land on a or b fail.');
    expect(handlerRow('sleep')).toHaveTextContent('2/3 live workersAttempts that land on a fail.');
    expect(handlerRow('echo')).toHaveTextContent('3/3');
  });

  it('filters the list to three or more workers without a handler, and back', async () => {
    const without = ['b', 'c', 'd'].map((id) => worker(id, { handlers: ['echo', 'sleep'], handlerCount: 2 }));
    renderPage(list([worker('a'), ...without, lost('z')]));
    await headline();
    fireEvent.click(screen.getByRole('button', { name: /^Live/ }));
    fireEvent.click(screen.getByRole('button', { name: 'Show the 3 without collect' }));
    expect(ids()).toEqual(['b', 'c', 'd']);
    const note = screen.getByRole('group', { name: 'Only workers without collect' });
    expect(note).toHaveFocus();
    expect(note).toHaveTextContent('Without collect');
    fireEvent.click(within(note).getByRole('button', { name: 'Clear' }));
    expect(ids()).toHaveLength(5);
    expect(screen.getByRole('table', { name: 'Workers' })).toHaveFocus();
  });

  it('draws fifty gaps at most, and says how many more there are', async () => {
    const names = Array.from({ length: 80 }, (_, i) => `h${String(i + 1)}`);
    renderPage(list([worker('a', { handlers: names.slice(0, 50), handlerCount: 50 }), worker('b', { handlers: names.slice(40), handlerCount: 40 })]));
    await headline();
    const card = screen.getByTestId('worker-handlers');
    expect(card).toHaveTextContent('70 of 80 are missing on 2 workers.');
    expect(card.querySelectorAll('li.gap')).toHaveLength(50);
    expect(card).toHaveTextContent('+20 more with a gap.');
    expect(card.querySelectorAll('li:not(.gap)')).toHaveLength(10);
    expect(cells('b')[0]).toContain('Lacks 40 handlers: h1, h2, h3, h4, h5, h6, h7, h8, h9, h10 and 30 more');
  });

  it('folds a long list without gaps', async () => {
    const names = Array.from({ length: 40 }, (_, i) => `h${String(i + 1)}`);
    renderPage(list([worker('a', { handlers: names, handlerCount: 40 }), worker('b', { handlers: names.slice(1), handlerCount: 39 })]));
    await headline();
    const card = screen.getByTestId('worker-handlers');
    expect(within(card).getAllByRole('listitem')).toHaveLength(13);
    fireEvent.click(within(card).getByRole('button', { name: 'Show all 40' }));
    expect(within(card).getAllByRole('listitem')).toHaveLength(40);
  });
});

describe('a long list', () => {
  const sixty = Array.from({ length: 60 }, (_, i) => worker(`go-${String(i + 1)}`));

  it('goes through pages of 25 and moves the focus to the table', async () => {
    renderPage(list(sixty));
    await headline();
    expect(ids()).toHaveLength(25);
    expect(screen.getByText(/Showing 1–25 of 60\./)).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Previous 25' })).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: 'Next 25' }));
    expect(screen.getByRole('table', { name: 'Workers' })).toHaveFocus();
    expect(ids()[0]).toBe('go-26');
    fireEvent.click(screen.getByRole('button', { name: 'Next 25' }));
    expect(screen.getByText(/Showing 51–60 of 60\./)).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Next 25' })).toBeNull();
    // The list gets shorter: the page that is left shows, not an empty one.
    answer = list(sixty.slice(0, 30));
    await pass(WORKERS_POLL_MS);
    expect(await screen.findByText(/Showing 26–30 of 30\./)).toBeInTheDocument();
  });

  it('is searched by id, and the search is in the address', async () => {
    renderPage(list(sixty));
    await headline();
    fireEvent.change(screen.getByRole('searchbox', { name: 'Find a worker by id' }), { target: { value: 'GO-5' } });
    await waitFor(() => {
      expect(ids()).toEqual(['go-5', ...Array.from({ length: 10 }, (_, i) => `go-${String(50 + i)}`)]);
    });
    expect(screen.getByTestId('where')).toHaveTextContent('?worker=GO-5');
    fireEvent.change(screen.getByRole('searchbox'), { target: { value: 'nobody' } });
    expect(await screen.findByText('No workers match.')).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: 'Clear' }));
    await waitFor(() => {
      expect(ids()).toHaveLength(25);
    });
    expect(screen.getByTestId('where')).toBeEmptyDOMElement();
  });

  it('keeps what is typed at once, before the address follows', async () => {
    renderPage(list(sixty));
    await headline();
    const box = screen.getByRole<HTMLInputElement>('searchbox');
    const env = globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean };
    // Outside act, as in a browser: act would also wait for the navigation that writes the address.
    env.IS_REACT_ACT_ENVIRONMENT = false;
    try {
      for (const text of ['g', 'go', 'go-5']) {
        // The setter of the browser, not the one React puts on the element to notice changes by code.
        Reflect.set(HTMLInputElement.prototype, 'value', text, box);
        box.dispatchEvent(new Event('input', { bubbles: true }));
        expect(box.value).toBe(text);
      }
    } finally {
      env.IS_REACT_ACT_ENVIRONMENT = true;
    }
    await waitFor(() => {
      expect(screen.getByTestId('where')).toHaveTextContent('?worker=go-5');
    });
    expect(box.value).toBe('go-5');
    expect(ids()).toHaveLength(11);
  });

  it('follows a link that brings another worker', async () => {
    const { router } = renderPage(list(sixty), '/workers?worker=go-7');
    await headline();
    fireEvent.change(screen.getByRole('searchbox'), { target: { value: 'go-60' } });
    await waitFor(() => {
      expect(ids()).toEqual(['go-60']);
    });
    await act(() => router.navigate('/workers?worker=go-8'));
    expect(screen.getByRole('searchbox')).toHaveValue('go-8');
    await act(() => router.navigate('/workers'));
    expect(screen.getByRole('searchbox')).toHaveValue('');
    expect(ids()).toHaveLength(25);
  });

  it('opens on a worker named in the address, also when the list is short', async () => {
    renderPage(list([worker('a'), worker('b')]), '/workers?worker=b');
    await headline();
    expect(ids()).toEqual(['b']);
    expect(screen.getByText(/Showing 1 of 2\./)).toBeInTheDocument();
    fireEvent.change(screen.getByRole('searchbox'), { target: { value: '' } });
    await waitFor(() => {
      expect(ids()).toEqual(['a', 'b']);
    });
    expect(screen.getByRole('searchbox')).toBeInTheDocument();
  });
});

describe('changes between two reads', () => {
  it('are said once, and an ordinary read says nothing', async () => {
    renderPage(list([worker('a'), worker('b')]));
    await headline();
    const status = screen.getByTestId('workers-announcer');
    expect(status).toHaveAttribute('role', 'status');
    await pass(WORKERS_POLL_MS);
    expect(reads).toBe(2);
    expect(status.textContent).toBe('');
    answer = list([worker('a'), lost('b')]);
    await pass(WORKERS_POLL_MS);
    await waitFor(() => {
      expect(status).toHaveTextContent('b is lost.');
    });
    answer = list([worker('a'), worker('b')]);
    await pass(WORKERS_POLL_MS);
    await waitFor(() => {
      expect(status).toHaveTextContent('b is live again.');
    });
  });

  it('are said again when the same sentence is news twice', async () => {
    const alive = ['a', 'b', 'c', 'd', 'e'];
    const without = (...gone: string[]) => list(alive.map((id) => (gone.includes(id) ? lost(id) : worker(id))));
    renderPage(without());
    await headline();
    const status = screen.getByTestId('workers-announcer');
    answer = without('a', 'b');
    await pass(WORKERS_POLL_MS);
    await waitFor(() => {
      expect(status).toHaveTextContent('2 workers are lost.');
    });
    const first = status.firstElementChild;
    answer = without('a', 'b', 'c', 'd');
    await pass(WORKERS_POLL_MS);
    await waitFor(() => {
      expect(status.firstElementChild).not.toBe(first);
    });
    expect(status).toHaveTextContent('2 workers are lost.');
    const second = status.firstElementChild;
    await pass(WORKERS_POLL_MS);
    expect(status.firstElementChild).toBe(second);
  });
});

describe('the worker label', () => {
  it('names the connection, and the build when the registry knows it', () => {
    expect(workerKindText('w-1')).toBe('Java');
    expect(workerKindText('w-1', { kind: 'java', version: '0.13.0' })).toBe('Java 0.13.0');
    expect(workerKindText('compose:go-1')).toBe('Remote');
    expect(workerKindText('compose:go-1', { kind: 'go', version: '0.13.0' })).toBe('Remote · go 0.13.0');
    expect(workerKindText('compose:go-1', { kind: null, version: '0.13.0' })).toBe('Remote · 0.13.0');
    expect(workerKindText('compose:go-1', { kind: 'k'.repeat(30), version: 'v'.repeat(50) })).toBe(`Remote · ${'k'.repeat(19)}… ${'v'.repeat(39)}…`);
  });

  it('counts the remote workers of a run', () => {
    expect(involvedWorkersLabel([])).toBe('workers involved');
    expect(involvedWorkersLabel(['a'])).toBe('worker involved');
    expect(involvedWorkersLabel(['a', 'b'])).toBe('workers involved');
    expect(involvedWorkersLabel(['a', 'b', 'c:1'])).toBe('workers involved, 1 remote');
    expect(involvedWorkersLabel(['c:1'])).toBe('remote worker involved');
    expect(involvedWorkersLabel(['c:1', 'c:2'])).toBe('remote workers involved');
  });

  it('takes the live process of an id', () => {
    const entry = (state: 'live' | 'lost', version: string) => ({ ...worker('a', { state, version }), state }) as never;
    expect(findWorker([entry('lost', '1'), entry('live', '2')], 'a')?.version).toBe('2');
    expect(findWorker([entry('lost', '1')], 'a')?.version).toBe('1');
    expect(findWorker(undefined, 'a')).toBeUndefined();
  });

  const task = {
    id: 't1',
    key: 'join',
    handler: 'sleep',
    state: 'RUNNING',
    attempt: 2,
    maxAttempts: 3,
    workerId: 'compose:go-3',
    leaseUntil: before(-20),
    leaseRenewedAt: before(5),
    startedAt: before(19),
    availableAt: null,
    updatedAt: null,
    error: null,
    idempotencyKey: null,
    fanOut: null,
    copiedFrom: null,
  };

  function renderInspector(given: Answer) {
    answer = given;
    const run = { id: 'r1', workflow: { id: 'w', name: 'etl', version: 1 }, state: 'RUNNING', tasks: [task], edges: [], fanOuts: [] } as unknown as RunDetail;
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    const element = <TaskInspector run={run} task={run.tasks[0] as RunDetail['tasks'][number]} now={READ_AT} onClose={() => undefined} />;
    render(
      <QueryClientProvider client={client}>
        <RouterProvider router={createMemoryRouter([{ path: '*', element }])} />
      </QueryClientProvider>,
    );
  }

  it('stands beside the worker of a running task, and grows when the registry answers', async () => {
    renderInspector(list([worker('compose:go-3')]));
    const inspector = await screen.findByTestId('inspector');
    expect(await within(inspector).findByText('Remote · go 0.13.0')).toBeInTheDocument();
    expect(inspector).toHaveTextContent('Handler sleep · on compose:go-3 Remote · go 0.13.0 · attempt 2 of 3');
    // Read once on the run detail.
    await pass(3 * WORKERS_POLL_MS);
    expect(reads).toBe(1);
  });

  it('stays short when the API cannot list workers', async () => {
    renderInspector(MISSING);
    const inspector = await screen.findByTestId('inspector');
    await waitFor(() => {
      expect(reads).toBe(1);
    });
    expect(inspector).toHaveTextContent('Handler sleep · on compose:go-3 Remote · attempt 2 of 3');
  });
});
