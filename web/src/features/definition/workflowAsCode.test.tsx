import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { App } from '../../App';
import { storeToken } from '../../auth/token';
import { Toaster } from '../../components/Toaster';
import { FORMAT_STORAGE_KEY } from './format';

// Counts compilations, so a test can tell a resend of what failed from a fresh compile of the editor text.
const compiles = vi.hoisted(() => ({ count: 0 }));
vi.mock('./text', async (importOriginal) => {
  const original = await importOriginal<typeof import('./text')>();
  return {
    ...original,
    compileDefinition: (...args: Parameters<typeof original.compileDefinition>) => {
      compiles.count++;
      return original.compileDefinition(...args);
    },
  };
});

const EXACT = '9007199254740993';
const DEFINITION = `{"name":"etl","tasks":[{"key":"extract","handler":"sleep","dependsOn":[],"input":{"millis":500,"sinceOrderId":${EXACT}},"maxAttempts":3,"backoffMillis":1000,"maxBackoffMillis":60000,"timeoutMillis":3600000}]}`;
const DETAIL = `{"name":"etl","latest":{"id":"v3","name":"etl","version":3,"createdAt":"2026-12-02T14:20:00Z","definition":${DEFINITION}},"versions":[{"id":"v3","version":3,"createdAt":"2026-12-02T14:20:00Z"}]}`;

const YAML = `name: thumbs
tasks:
  - key: list
    handler: echo
  - key: resize
    handler: thumbnail
    dependsOn: [list]
  - key: collect
    handler: collect
    dependsOn: [resise]
`;

type Answer = { status?: number; body: string; type?: string } | 'network';
let routes: Record<string, (init?: RequestInit) => Answer>;
const posts: { path: string; body: string }[] = [];

const fetchMock = vi.fn((input: RequestInfo | URL, init?: RequestInit) => {
  const url = new URL(typeof input === 'string' ? input : input instanceof URL ? input.href : input.url, 'http://localhost');
  const key = `${init?.method ?? 'GET'} ${url.pathname}${url.search}`;
  if (init?.method === 'POST') posts.push({ path: `${url.pathname}${url.search}`, body: typeof init.body === 'string' ? init.body : '' });
  const route = routes[key];
  const answer: Answer = route ? route(init) : { status: 404, body: '{"title":"Not found","status":404}', type: 'application/problem+json' };
  if (answer === 'network') return Promise.reject(new TypeError('Failed to fetch'));
  return Promise.resolve(new Response(answer.body, { status: answer.status ?? 200, headers: { 'Content-Type': answer.type ?? 'application/json' } }));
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

const clipboard = { writeText: vi.fn<(text: string) => Promise<void>>(() => Promise.resolve()) };
let saved: Blob[] = [];
let downloads: string[] = [];

beforeEach(() => {
  routes = {
    'GET /api/workflows': () => ({ body: '{"items":[{"name":"etl","latestVersion":3,"versionCount":1,"updatedAt":"2026-12-02T14:20:00Z"}]}' }),
    'GET /api/workflows/etl': () => ({ body: DETAIL }),
    'GET /api/runs?page=0&size=50': () => ({ body: '{"items":[],"page":0,"size":50,"total":0}' }),
  };
  posts.length = 0;
  saved = [];
  downloads = [];
  vi.stubGlobal('fetch', fetchMock);
  Object.defineProperty(navigator, 'clipboard', { value: clipboard, configurable: true });
  clipboard.writeText.mockClear();
  URL.createObjectURL = vi.fn((blob: Blob) => {
    saved.push(blob);
    return 'blob:download';
  });
  URL.revokeObjectURL = vi.fn();
  vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (this: HTMLAnchorElement) {
    downloads.push(this.download);
  });
  localStorage.clear();
  storeToken('flowyard-test-token-0123456789');
});

afterEach(() => {
  vi.restoreAllMocks();
});

const editor = () => screen.getByRole('textbox', { name: /^Definition (JSON|YAML)$/ });

describe('Workflows page: the stored definition', () => {
  it('shows, copies and downloads the exact literal as JSON and as YAML', async () => {
    renderAt('/workflows/etl');
    const code = await screen.findByRole('region', { name: 'Definition of etl version 3' });
    expect(code).toHaveTextContent(`"sinceOrderId": ${EXACT}`);
    expect(screen.queryByRole('button', { name: 'Copy JSON' })).not.toBeInTheDocument();

    fireEvent.click(screen.getByRole('button', { name: 'Copy' }));
    await waitFor(() => {
      expect(clipboard.writeText).toHaveBeenCalledTimes(1);
    });
    expect(clipboard.writeText.mock.calls[0]?.[0]).toContain(`"sinceOrderId": ${EXACT}`);
    expect(await screen.findByText('Copied etl v3 as JSON.')).toBeInTheDocument();

    const download = screen.getByRole('button', { name: 'Download' });
    expect(download).toHaveAttribute('title', 'etl-v3.json');
    fireEvent.click(download);
    expect(downloads).toEqual(['etl-v3.json']);
    expect(await saved[0]?.text()).toContain(`"sinceOrderId": ${EXACT}`);

    // YAML: the switch is remembered for both pages.
    const formats = screen.getByRole('group', { name: 'Definition format' });
    fireEvent.click(within(formats).getByRole('button', { name: 'YAML' }));
    expect(localStorage.getItem(FORMAT_STORAGE_KEY)).toBe('yaml');
    await waitFor(() => {
      expect(screen.getByRole('region', { name: 'Definition of etl version 3' })).toHaveTextContent(`sinceOrderId: ${EXACT}`);
    });
    expect(screen.getByRole('button', { name: 'Download' })).toHaveAttribute('title', 'etl-v3.flowyard.yaml');
    fireEvent.click(screen.getByRole('button', { name: 'Copy' }));
    await waitFor(() => {
      expect(clipboard.writeText).toHaveBeenCalledTimes(2);
    });
    expect(clipboard.writeText.mock.calls[1]?.[0]).toContain(`sinceOrderId: ${EXACT}`);
    fireEvent.click(screen.getByRole('button', { name: 'Download' }));
    expect(downloads).toEqual(['etl-v3.json', 'etl-v3.flowyard.yaml']);
    const yaml = (await saved[1]?.text()) ?? '';
    expect(yaml.startsWith('# etl version 3, stored form (defaults filled in)\nname: etl\n')).toBe(true);
    expect(yaml).toContain(`sinceOrderId: ${EXACT}`);
  });
});

describe('Register page', () => {
  it('starts empty, and fills the sample in the chosen format', async () => {
    localStorage.setItem(FORMAT_STORAGE_KEY, 'yaml');
    renderAt('/workflows/new');
    expect(await screen.findByRole('textbox', { name: 'Definition YAML' })).toHaveValue('');
    expect(screen.getByText('Empty')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Check' })).toBeDisabled();
    fireEvent.click(screen.getByRole('button', { name: 'Load sample' }));
    expect((editor() as HTMLTextAreaElement).value).toContain('name: hello-flow\ntasks:\n  - key: fetch');
    expect(screen.getByText('16 lines · compiled in the browser')).toBeInTheDocument();
  });

  it('offers YAML when text that is not JSON is pasted into an empty JSON editor', async () => {
    renderAt('/workflows/new');
    const box = await screen.findByRole('textbox', { name: 'Definition JSON' });
    fireEvent.paste(box, { clipboardData: { getData: () => 'name: hello\ntasks: []' } });
    fireEvent.change(box, { target: { value: 'name: hello\ntasks: []' } });
    expect(screen.getByText(/Read it as YAML\?/)).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: 'Switch to YAML' }));
    expect(screen.getByRole('textbox', { name: 'Definition YAML' })).toHaveValue('name: hello\ntasks: []');
    expect(screen.queryByText(/Read it as YAML\?/)).not.toBeInTheDocument();
  });

  it('converts a valid definition between the formats and refuses to convert an invalid one', async () => {
    renderAt('/workflows/new');
    fireEvent.change(await screen.findByRole('textbox', { name: 'Definition JSON' }), { target: { value: DEFINITION } });
    const formats = screen.getByRole('group', { name: 'Format' });
    fireEvent.click(within(formats).getByRole('button', { name: 'YAML' }));
    const yaml = await screen.findByRole('textbox', { name: 'Definition YAML' });
    expect((yaml as HTMLTextAreaElement).value).toContain(`sinceOrderId: ${EXACT}`);

    fireEvent.change(yaml, { target: { value: 'name: x\ntasks:\n  - key: a\n    handler: echo\n    input: {flag: on}\n' } });
    fireEvent.click(within(formats).getByRole('button', { name: 'JSON' }));
    const alert = await screen.findByRole('alert');
    expect(within(alert).getByRole('heading', { name: '“on” reads two ways.' })).toBeInTheDocument();
    expect(within(alert).getByText('compiled in the browser · nothing sent')).toBeInTheDocument();
    // The editor keeps its text and its format.
    expect(screen.getByRole<HTMLTextAreaElement>('textbox', { name: 'Definition YAML' }).value).toContain('flag: on');
    expect(posts).toHaveLength(0);
  });

  it('refuses ambiguous YAML in the browser, marks the line and jumps to the column', async () => {
    localStorage.setItem(FORMAT_STORAGE_KEY, 'yaml');
    const { container } = renderAt('/workflows/new');
    const box = await screen.findByRole('textbox', { name: 'Definition YAML' });
    fireEvent.change(box, { target: { value: 'name: x\ntasks:\n  - key: a\n    handler: echo\n    input:\n      overwrite: yes\n' } });
    fireEvent.click(screen.getByRole('button', { name: 'Check' }));
    const alert = await screen.findByRole('alert');
    expect(within(alert).getByTestId('violation')).toHaveTextContent(/YAML_AMBIGUOUS_SCALAR · tasks\[0\]\.input\.overwrite/);
    expect(screen.getByText('Line 6 needs a look')).toBeInTheDocument();
    expect(container.querySelector('.editor__gutter .bad')).toHaveTextContent('6');
    expect(container.querySelector('.editor__under u')).toHaveTextContent('yes');
    expect(within(alert).getByText('true')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Check' })).toBeDisabled();
    expect(screen.getByRole('button', { name: 'Register' })).toBeDisabled();

    window.scrollTo = vi.fn();
    fireEvent.click(within(alert).getByRole('button', { name: 'Line 6, column 18' }));
    expect(box).toHaveFocus();
    expect((box as HTMLTextAreaElement).selectionStart).toBe('name: x\ntasks:\n  - key: a\n    handler: echo\n    input:\n'.length + 17);
    expect(posts).toHaveLength(0);

    // The first edit clears the marks and frees the buttons.
    fireEvent.change(box, { target: { value: 'name: x\ntasks:\n  - key: a\n    handler: echo\n    input:\n      overwrite: "yes"\n' } });
    expect(container.querySelector('.editor__gutter .bad')).toBeNull();
    expect(screen.getByRole('button', { name: 'Check' })).toBeEnabled();
  });

  it('marks API violations of a YAML source on its YAML lines', async () => {
    localStorage.setItem(FORMAT_STORAGE_KEY, 'yaml');
    routes['POST /api/workflows?dryRun=true'] = () => ({
      status: 400,
      type: 'application/problem+json',
      body: JSON.stringify({
        type: 'urn:flowyard:problem:invalid-workflow',
        title: 'Invalid workflow definition',
        status: 400,
        violations: [
          { code: 'UNKNOWN_HANDLER', path: 'tasks[1].handler', message: "unknown handler 'thumbnail'" },
          { code: 'MISSING_DEPENDENCY', path: 'tasks[2].dependsOn[0]', message: "task 'collect' depends on unknown task 'resise'" },
        ],
      }),
    });
    const { container } = renderAt('/workflows/new');
    fireEvent.change(await screen.findByRole('textbox', { name: 'Definition YAML' }), { target: { value: YAML } });
    fireEvent.click(screen.getByRole('button', { name: 'Check' }));
    const alert = await screen.findByRole('alert');
    expect(within(alert).getByRole('heading', { name: 'Two problems in this definition.' })).toBeInTheDocument();
    expect(within(alert).getByText('dry run · 400 · application/problem+json')).toBeInTheDocument();
    expect(within(alert).getByRole('button', { name: 'Line 6' })).toBeInTheDocument();
    expect(within(alert).getByRole('button', { name: 'Line 10' })).toBeInTheDocument();
    expect(screen.getByText('Lines 6, 10 need a look')).toBeInTheDocument();
    expect([...container.querySelectorAll('.editor__under u')].map((u) => u.textContent)).toEqual(['thumbnail', 'resise']);
    // Only compiled JSON was sent.
    expect(posts).toEqual([
      {
        path: '/api/workflows?dryRun=true',
        body: '{"name":"thumbs","tasks":[{"key":"list","handler":"echo"},{"key":"resize","handler":"thumbnail","dependsOn":["list"]},{"key":"collect","handler":"collect","dependsOn":["resise"]}]}',
      },
    ]);
  });

  it('checks without registering, offers the version it found, and notices edits', async () => {
    routes['POST /api/workflows?dryRun=true'] = () => ({ body: `{"name":"etl","outcome":"new-version","version":4,"definition":${DEFINITION}}` });
    renderAt('/workflows/new');
    const box = await screen.findByRole('textbox', { name: 'Definition JSON' });
    fireEvent.change(box, { target: { value: DEFINITION } });
    fireEvent.click(screen.getByRole('button', { name: 'Check' }));
    expect(await screen.findByRole('heading', { name: 'Registering makes version 4.' })).toBeInTheDocument();
    expect(screen.getByText('Passed the check')).toBeInTheDocument();
    expect(screen.getByRole('region', { name: 'Stored form of etl' })).toHaveTextContent(`"sinceOrderId": ${EXACT}`);
    expect(screen.getByRole('button', { name: 'Register as v4' })).toBeEnabled();

    fireEvent.change(box, { target: { value: `${DEFINITION} ` } });
    expect(screen.getByText(/The definition changed since this check\./)).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Register' })).toBeEnabled();
    expect(posts.map((p) => p.path)).toEqual(['/api/workflows?dryRun=true']);
  });

  it('says unchanged with the version that already has this stored form', async () => {
    localStorage.setItem(FORMAT_STORAGE_KEY, 'yaml');
    routes['POST /api/workflows?dryRun=true'] = () => ({ body: `{"name":"etl","outcome":"unchanged","version":3,"definition":${DEFINITION}}` });
    renderAt('/workflows/new');
    fireEvent.change(await screen.findByRole('textbox', { name: 'Definition YAML' }), { target: { value: 'name: etl\ntasks:\n  - key: a\n    handler: echo\n' } });
    fireEvent.click(screen.getByRole('button', { name: 'Check' }));
    expect(await screen.findByRole('heading', { name: 'Nothing would change.' })).toBeInTheDocument();
    expect(screen.getByRole('link', { name: 'Open v3' })).toHaveAttribute('href', '/workflows/etl?v=3');
    // The stored form is shown in the editor's format.
    await waitFor(() => {
      expect(screen.getByRole('region', { name: 'Stored form of etl' })).toHaveTextContent(`sinceOrderId: ${EXACT}`);
    });
  });

  it("shows Couldn't check when the API does not answer, and retries", async () => {
    routes['POST /api/workflows?dryRun=true'] = () => 'network';
    renderAt('/workflows/new');
    fireEvent.change(await screen.findByRole('textbox', { name: 'Definition JSON' }), { target: { value: DEFINITION } });
    fireEvent.click(screen.getByRole('button', { name: 'Check' }));
    expect(await screen.findByRole('heading', { name: "Couldn't check." })).toBeInTheDocument();
    routes['POST /api/workflows?dryRun=true'] = () => ({ body: `{"name":"etl","outcome":"new-workflow","version":1,"definition":${DEFINITION}}` });
    fireEvent.click(screen.getByRole('button', { name: 'Try again' }));
    expect(await screen.findByRole('heading', { name: 'Registering creates etl.' })).toBeInTheDocument();
  });

  it("shows the API's own words for a 415 and marks nothing", async () => {
    routes['POST /api/workflows?dryRun=true'] = () => ({
      status: 415,
      type: 'application/problem+json',
      body: JSON.stringify({ type: 'urn:flowyard:problem:unsupported-media-type', title: 'Unsupported media type', status: 415, detail: 'POST /workflows takes application/json.' }),
    });
    const { container } = renderAt('/workflows/new');
    fireEvent.change(await screen.findByRole('textbox', { name: 'Definition JSON' }), { target: { value: DEFINITION } });
    fireEvent.click(screen.getByRole('button', { name: 'Check' }));
    const alert = await screen.findByRole('alert');
    expect(within(alert).getByRole('heading', { name: 'The API only takes JSON.' })).toBeInTheDocument();
    expect(within(alert).getByText(/unsupported-media-type\s*POST \/workflows takes application\/json\./)).toBeInTheDocument();
    expect(container.querySelector('.editor__gutter .bad')).toBeNull();
  });

  it('registers the compiled JSON of a YAML source and keeps the text when the API is unreachable', async () => {
    localStorage.setItem(FORMAT_STORAGE_KEY, 'yaml');
    routes['POST /api/workflows'] = () => 'network';
    renderAt('/workflows/new');
    const box = await screen.findByRole('textbox', { name: 'Definition YAML' });
    fireEvent.change(box, { target: { value: 'name: etl\ntasks:\n  - key: a\n    handler: echo\n' } });
    fireEvent.click(screen.getByRole('button', { name: 'Register' }));
    const toast = await screen.findByText("Couldn't reach the API. Nothing was registered.");
    expect(toast).toBeInTheDocument();
    expect(posts).toEqual([{ path: '/api/workflows', body: '{"name":"etl","tasks":[{"key":"a","handler":"echo"}]}' }]);
    expect(box).toHaveValue('name: etl\ntasks:\n  - key: a\n    handler: echo\n');

    routes['POST /api/workflows'] = () => ({ status: 201, body: '{"id":"w","name":"etl","version":4,"createdAt":"2026-12-12T00:00:00Z","definition":{"name":"etl","tasks":[]}}' });
    fireEvent.click(screen.getByRole('button', { name: 'Try again' }));
    expect(await screen.findByText('Registered etl, version 4.')).toBeInTheDocument();
  });

  it('lets a 409 be sent again as it is, but keeps a refused text refused', async () => {
    let answer = 0;
    routes['POST /api/workflows'] = () =>
      answer++ === 0
        ? { status: 409, type: 'application/problem+json', body: '{"title":"Conflict","status":409,"detail":"another registration won the version race"}' }
        : { status: 201, body: '{"id":"w","name":"etl","version":4,"createdAt":"2026-12-12T00:00:00Z","definition":{"name":"etl","tasks":[]}}' };
    renderAt('/workflows/new');
    fireEvent.change(await screen.findByRole('textbox', { name: 'Definition JSON' }), { target: { value: DEFINITION } });
    fireEvent.click(screen.getByRole('button', { name: 'Register' }));
    expect(await screen.findByText('another registration won the version race')).toBeInTheDocument();
    const register = screen.getByRole('button', { name: 'Register' });
    expect(register).toBeEnabled();
    fireEvent.click(register);
    expect(await screen.findByText('Registered etl, version 4.')).toBeInTheDocument();
    expect(posts.map((p) => p.body)).toEqual([DEFINITION, DEFINITION]);
  });

  it('does not lock the text after a 429', async () => {
    routes['POST /api/workflows?dryRun=true'] = () => ({ status: 429, type: 'application/problem+json', body: '{"title":"Too many requests","status":429,"detail":"slow down"}' });
    renderAt('/workflows/new');
    fireEvent.change(await screen.findByRole('textbox', { name: 'Definition JSON' }), { target: { value: DEFINITION } });
    fireEvent.click(screen.getByRole('button', { name: 'Check' }));
    expect(await screen.findByText('slow down')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Check' })).toBeEnabled();
    expect(screen.getByRole('button', { name: 'Register' })).toBeEnabled();
  });

  it('retries exactly the failed registration, and drops Try again once the text changes, a new send starts or the page is left', async () => {
    routes['POST /api/workflows'] = () => 'network';
    renderAt('/workflows/new');
    const box = await screen.findByRole('textbox', { name: 'Definition JSON' });
    fireEvent.change(box, { target: { value: DEFINITION } });
    compiles.count = 0;
    fireEvent.click(screen.getByRole('button', { name: 'Register' }));
    fireEvent.click(await screen.findByRole('button', { name: 'Try again' }));
    await waitFor(() => {
      expect(posts).toHaveLength(2);
    });
    // The very body that failed, not a new compile of whatever the editor holds.
    expect(posts[1]?.body).toBe(posts[0]?.body);
    expect(compiles.count).toBe(1);

    // An edit: what Try again would send is no longer what the editor shows.
    await screen.findByRole('button', { name: 'Try again' });
    fireEvent.change(box, { target: { value: `${DEFINITION} ` } });
    expect(screen.queryByRole('button', { name: 'Try again' })).not.toBeInTheDocument();

    // A new Register replaces it.
    fireEvent.click(screen.getByRole('button', { name: 'Register' }));
    await screen.findByRole('button', { name: 'Try again' });
    expect(posts).toHaveLength(3);
    expect(posts[2]?.body).toBe(`${DEFINITION} `);

    // Leaving the page takes it along: nothing is registered from another page.
    fireEvent.click(within(screen.getByRole('navigation', { name: 'Breadcrumb' })).getByRole('link', { name: 'Workflows' }));
    await screen.findByRole('heading', { level: 1, name: 'Workflows' });
    expect(screen.queryByRole('button', { name: 'Try again' })).not.toBeInTheDocument();
    expect(posts).toHaveLength(3);
  });

  it("keeps its own format when another tab changes the remembered one", async () => {
    renderAt('/workflows/new');
    fireEvent.change(await screen.findByRole('textbox', { name: 'Definition JSON' }), { target: { value: DEFINITION } });
    localStorage.setItem(FORMAT_STORAGE_KEY, 'yaml');
    act(() => {
      window.dispatchEvent(new StorageEvent('storage', { key: FORMAT_STORAGE_KEY, newValue: 'yaml' }));
    });
    expect(screen.getByRole('textbox', { name: 'Definition JSON' })).toHaveValue(DEFINITION);
  });

  it('announces the Check result in a live region', async () => {
    routes['POST /api/workflows?dryRun=true'] = () => ({ body: `{"name":"etl","outcome":"new-version","version":4,"definition":${DEFINITION}}` });
    renderAt('/workflows/new');
    fireEvent.change(await screen.findByRole('textbox', { name: 'Definition JSON' }), { target: { value: DEFINITION } });
    fireEvent.click(screen.getByRole('button', { name: 'Check' }));
    const live = screen.getAllByRole('status').find((el) => el.getAttribute('aria-live') === 'polite' && el.classList.contains('sr-only'));
    await waitFor(() => {
      expect(live).toHaveTextContent('Passed the check. Registering makes version 4.');
    });
  });

  it('indents on Tab, and lets Escape then Tab leave the editor', async () => {
    renderAt('/workflows/new');
    const box = await screen.findByRole('textbox', { name: 'Definition JSON' });
    fireEvent.change(box, { target: { value: 'ab' } });
    (box as HTMLTextAreaElement).setSelectionRange(1, 1);
    expect(fireEvent.keyDown(box, { key: 'Tab' })).toBe(false);
    expect(box).toHaveValue('a  b');
    fireEvent.keyDown(box, { key: 'Escape' });
    expect(fireEvent.keyDown(box, { key: 'Tab' })).toBe(true);
    expect(box).toHaveValue('a  b');
    // Only the next Tab: after it, Tab indents again.
    expect(fireEvent.keyDown(box, { key: 'Tab' })).toBe(false);
  });

  it('never overwrites text typed while a format switch converts', async () => {
    renderAt('/workflows/new');
    const box = await screen.findByRole('textbox', { name: 'Definition JSON' });
    fireEvent.change(box, { target: { value: DEFINITION } });
    fireEvent.click(within(screen.getByRole('group', { name: 'Format' })).getByRole('button', { name: 'YAML' }));
    expect(box).toHaveAttribute('readonly');
    fireEvent.change(box, { target: { value: '{"name":"typed","tasks":[]}' } });
    await waitFor(() => {
      expect(box).not.toHaveAttribute('readonly');
    });
    expect(screen.getByRole('textbox', { name: 'Definition JSON' })).toHaveValue('{"name":"typed","tasks":[]}');
  });
});

