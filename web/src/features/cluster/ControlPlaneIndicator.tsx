import { Link } from 'react-router';
import { plural } from '../../domain/format';
import { useClusterState } from './clusterStore';
import { indicatorState } from './clusterView';

/** Pips beyond this many read as a crowd; the count beside them says the rest. */
const MAX_PIPS = 5;

/**
 * Beside the stream status: who leads the control plane, one pip per replica (the filled one
 * leads). Amber while nobody holds the lock. Hidden against an API without /cluster.
 */
export function ControlPlaneIndicator() {
  const { view } = useClusterState();
  const state = indicatorState(view);
  if (state.kind === 'hidden') return null;

  const electing = state.kind === 'electing';
  const pips = Math.min(Math.max(state.replicas, 1), MAX_PIPS);
  const label = electing
    ? `Control plane: electing a leader, ${plural(state.replicas, 'replica')}`
    : `Control plane: leader ${state.leader}, ${plural(state.replicas, 'replica')}`;

  return (
    <Link
      to="/internals#control-plane"
      className={`cp${electing ? ' cp--electing' : ''}`}
      aria-label={label}
      title={label}
      data-testid="control-plane-indicator"
      data-state={electing ? 'electing' : state.replicas > 1 ? 'replicated' : 'single'}
    >
      <span className="cp__pips" aria-hidden="true">
        {Array.from({ length: pips }, (_, i) => (
          <i key={i} className={!electing && i === 0 ? 'lead' : undefined} />
        ))}
      </span>
      {electing ? (
        <b>Electing leader</b>
      ) : (
        <>
          Leader <b className="mono cp__id">{state.leader}</b>
          {state.replicas > 1 && <span className="cp__n">· {state.replicas}</span>}
        </>
      )}
    </Link>
  );
}
