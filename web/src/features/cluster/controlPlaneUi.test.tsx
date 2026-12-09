import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act, render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router';
import { describe, expect, it } from 'vitest';
import { clusterKeys, toClusterSnapshot } from '../../api/cluster';
import { createDispatcher } from '../../events/dispatch';
import { readCluster, type ClusterState } from './clusterStore';
import { applySnapshot, noteTrouble, type ClusterView } from './clusterView';
import { ControlPlaneCard } from './ControlPlaneCard';
import { ControlPlaneIndicator } from './ControlPlaneIndicator';

const A = '0f9e8d7c6b5a';
const B = 'a1b2c3d4e5f6';
const T0 = Date.parse('2026-12-09T10:00:00.000Z');
const timing = { acquireIntervalMillis: 1000, demoteAfterMillis: 4000, sessionTimeoutMillis: 6000 };

function view(leader: string | null, replicas: string[], epoch = 7): ClusterView {
  return applySnapshot(
    null,
    toClusterSnapshot({
      servedBy: replicas[0],
      leaderInstanceId: leader,
      term: { epoch, instanceId: A, since: new Date(T0).toISOString() },
      instances: replicas.map((id) => ({ instanceId: id, connectedAt: new Date(T0).toISOString() })),
      timing,
    }),
    T0,
  );
}

function setup(state: ClusterState) {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false, staleTime: Infinity } } });
  client.setQueryData(clusterKeys.view, state);
  const ui = render(
    <QueryClientProvider client={client}>
      <MemoryRouter initialEntries={['/internals']}>
        <ControlPlaneIndicator />
        <ControlPlaneCard />
      </MemoryRouter>
    </QueryClientProvider>,
  );
  return { client, ...ui };
}

const indicator = () => screen.queryByTestId('control-plane-indicator');

describe('the control-plane indicator', () => {
  it('is hidden against an API without /cluster, and so is the card', () => {
    setup({ supported: false, view: null, failed: false });
    expect(indicator()).toBeNull();
    expect(screen.queryByTestId('control-plane-card')).toBeNull();
  });

  it('shows the single replica as leader, without a count', () => {
    setup({ supported: true, view: view(A, [A]), failed: false });
    const pill = indicator();
    expect(pill).toHaveAttribute('data-state', 'single');
    expect(pill).toHaveTextContent(`Leader ${A}`);
    expect(pill).not.toHaveTextContent('·');
    expect(pill).toHaveAccessibleName(`Control plane: leader ${A}, 1 replica`);
    expect(pill).toHaveAttribute('href', '/internals#control-plane');
  });

  it('shows the leader and the replica count when several run', () => {
    setup({ supported: true, view: view(A, [A, B]), failed: false });
    expect(indicator()).toHaveAttribute('data-state', 'replicated');
    expect(indicator()).toHaveTextContent(`Leader ${A}· 2`);
    expect(indicator()?.querySelectorAll('.cp__pips i')).toHaveLength(2);
    expect(indicator()?.querySelectorAll('.cp__pips i.lead')).toHaveLength(1);
  });

  it('says "Electing leader" while nobody holds the lock', () => {
    setup({ supported: true, view: view(null, [B]), failed: false });
    expect(indicator()).toHaveAttribute('data-state', 'electing');
    expect(indicator()).toHaveTextContent('Electing leader');
    expect(screen.getByTestId('control-plane-card')).toHaveTextContent('Electing');
  });

  it('follows leader.changed from the stream at once', async () => {
    const { client } = setup({ supported: true, view: view(A, [A, B]), failed: false });
    const dispatcher = createDispatcher(client);
    act(() => {
      dispatcher.dispatch({ type: 'leader.changed', epoch: 8, instanceId: B, ts: new Date(T0 + 60_000).toISOString() });
    });
    await waitFor(() => {
      expect(indicator()).toHaveTextContent(`Leader ${B}`);
    });
    expect(readCluster(client).view?.handovers.map((h) => h.epoch)).toEqual([8]);
    // The same event again (a second stream, a replay) adds nothing.
    act(() => {
      dispatcher.dispatch({ type: 'leader.changed', epoch: 8, instanceId: B, ts: new Date(T0 + 60_000).toISOString() });
    });
    expect(readCluster(client).view?.handovers).toHaveLength(1);
    dispatcher.dispose();
  });
});

describe('the Internals card', () => {
  it('lists the replicas with role and connection time, and which one served the page', () => {
    setup({ supported: true, view: view(A, [A, B]), failed: false });
    const card = screen.getByTestId('control-plane-card');
    const rows = within(card).getAllByTestId('replica');
    expect(rows).toHaveLength(2);
    expect(rows[0]).toHaveTextContent(`${A}Leader`);
    expect(rows[0]).toHaveTextContent('served this page');
    expect(rows[1]).toHaveTextContent(`${B}Standby`);
    expect(within(card).getByTestId('cluster-epoch')).toHaveTextContent('7');
    expect(card).toHaveTextContent('None since this dashboard opened.');
  });

  it('shows each handover with its duration, measured or as an upper bound', () => {
    let v: ClusterView = view(A, [A, B]);
    v = noteTrouble(v, T0 + 10_000) ?? v;
    v = applySnapshot(v, toClusterSnapshot({ ...v.snapshot, leaderInstanceId: B, term: { epoch: 8, instanceId: B, since: 'x' } }), T0 + 11_100);
    v = applySnapshot(v, toClusterSnapshot({ ...v.snapshot, leaderInstanceId: A, term: { epoch: 9, instanceId: A, since: 'y' } }), T0 + 14_000);
    setup({ supported: true, view: v, failed: false });
    const durations = screen.getAllByTestId('handover-duration').map((d) => d.textContent);
    expect(durations).toEqual(['≤ 2.9 s', '1.1 s']);
    const rows = screen.getAllByTestId('handover');
    expect(rows[0]).toHaveTextContent(`${B}→${A}`);
    expect(rows[1]).toHaveTextContent(`${A}→${B}`);
  });

  it('counts the open handover while an election is under way', () => {
    let v: ClusterView = view(A, [A, B]);
    v = noteTrouble(v, Date.now() - 1500) ?? v;
    v = applySnapshot(v, toClusterSnapshot({ ...v.snapshot, leaderInstanceId: null, instances: [{ instanceId: B }] }), Date.now());
    setup({ supported: true, view: v, failed: false });
    const open = screen.getByTestId('handover-open');
    expect(open).toHaveTextContent(`${A}→electing`);
    expect(open.textContent).toMatch(/1\.[5-9] s$/);
  });

  it('says so when the control plane could not be read', () => {
    setup({ supported: null, view: null, failed: true });
    expect(screen.getByTestId('control-plane-card')).toHaveTextContent('could not be read');
    expect(indicator()).toBeNull();
  });
});
