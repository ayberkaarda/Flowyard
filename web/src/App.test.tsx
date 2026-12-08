import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { render, screen } from '@testing-library/react';
import { MemoryRouter } from 'react-router';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { App } from './App';

// React Flow measures the DOM, which jsdom cannot do; the graph has its own layout tests.
vi.mock('./features/dag/DagView', () => ({
  DagView: ({ ariaLabel }: { ariaLabel: string }) => <div role="figure" aria-label={ariaLabel} />,
}));

function renderAt(path: string) {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(
    <QueryClientProvider client={client}>
      <MemoryRouter initialEntries={[path]}>
        <App />
      </MemoryRouter>
    </QueryClientProvider>,
  );
}

describe('App shell', () => {
  beforeEach(() => {
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue(new Response(JSON.stringify({ status: 'UP' }), { status: 200 })),
    );
  });

  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('redirects to Runs and shows the empty state with the sample graph', async () => {
    renderAt('/');
    expect(await screen.findByRole('heading', { level: 1, name: 'Runs' })).toBeInTheDocument();
    expect(screen.getByText('No runs yet')).toBeInTheDocument();
    expect(await screen.findByRole('figure', { name: /sample workflow graph/i })).toBeInTheDocument();
    expect(screen.getByRole('list', { name: /task state legend/i }).children).toHaveLength(8);
  });

  it('offers navigation to every section and marks the current one', () => {
    renderAt('/dead-letters');
    const nav = screen.getByRole('navigation', { name: 'Primary' });
    for (const label of ['Runs', 'Workflows', 'Dead letters']) {
      expect(nav).toContainElement(screen.getByRole('link', { name: label }));
    }
    expect(screen.getByRole('link', { name: 'Dead letters' })).toHaveAttribute('aria-current', 'page');
  });

  it('shows the API as online once the health check answers UP', async () => {
    renderAt('/workflows');
    expect(await screen.findByText('API online')).toBeInTheDocument();
  });
});
