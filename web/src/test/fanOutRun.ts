import { toRunDetail } from '../api/normalize';
import type { RunDetail } from '../api/types';
import type { RunGraphExtended } from '../events/eventTypes';

/** Fixtures for the thumbnails example: list -> resize (fan-out) -> collect -> publish. */
export const RUN_ID = 'run-fan';
export const T0 = Date.parse('2026-12-09T10:15:00.000Z');
export const at = (seconds: number) => new Date(T0 + seconds * 1000).toISOString();

const task = (id: string, key: string, state: string, extra: Record<string, unknown> = {}) => ({
  id,
  key,
  taskKey: key,
  handler: key === 'collect' ? 'collect' : 'echo',
  state,
  attempt: state === 'SUCCEEDED' || state === 'RUNNING' ? 1 : 0,
  maxAttempts: 3,
  updatedAt: at(0),
  fanOut: null,
  ...extra,
});

/** The run before the source returned: no children, a structural edge list -> collect. */
export function beforeExpansion(listState = 'RUNNING'): RunDetail {
  return toRunDetail({
    id: RUN_ID,
    workflow: { id: 'w', name: 'thumbnails', version: 1 },
    state: 'RUNNING',
    createdAt: at(-5),
    tasks: [task('a1', 'list', listState), task('c1', 'collect', 'PENDING'), task('d1', 'publish', 'PENDING')],
    edges: [
      { parent: 'list', child: 'collect', fanOut: 'resize' },
      { parent: 'collect', child: 'publish', fanOut: null },
    ],
    fanOuts: [
      { key: 'resize', from: 'list', path: '$.items', handler: 'sleep', maxAttempts: 3, maxItems: 50, joins: ['collect'], expanded: false, count: null },
    ],
  });
}

export function graphExtended(count: number, ts = at(2)): RunGraphExtended {
  return {
    type: 'run.graph_extended',
    runId: RUN_ID,
    fanOut: 'resize',
    source: 'list',
    joins: ['collect'],
    count,
    handler: 'sleep',
    maxAttempts: 3,
    tasks: Array.from({ length: count }, (_, i) => ({ id: `b${String(i)}`, key: `resize[${String(i)}]`, index: i, idempotencyKey: `${RUN_ID}:resize[${String(i)}]` })),
    ts,
  };
}

/** The run as GET /runs/{id} returns it after the fan-out expanded into `count` children. */
export function afterExpansion(count: number, childState = 'READY'): RunDetail {
  const children = Array.from({ length: count }, (_, i) =>
    task(`b${String(i)}`, `resize[${String(i)}]`, childState, { handler: 'sleep', fanOut: { key: 'resize', index: i }, updatedAt: at(2) }),
  );
  return toRunDetail({
    id: RUN_ID,
    workflow: { id: 'w', name: 'thumbnails', version: 1 },
    state: 'RUNNING',
    createdAt: at(-5),
    tasks: [task('a1', 'list', 'SUCCEEDED'), ...children, task('c1', 'collect', 'PENDING'), task('d1', 'publish', 'PENDING')],
    edges: [
      ...children.map((c) => ({ parent: 'list', child: c.key, fanOut: null })),
      { parent: 'list', child: 'collect', fanOut: 'resize' },
      ...children.map((c) => ({ parent: c.key, child: 'collect', fanOut: null })),
      { parent: 'collect', child: 'publish', fanOut: null },
    ],
    fanOuts: [
      { key: 'resize', from: 'list', path: '$.items', handler: 'sleep', maxAttempts: 3, maxItems: 50, joins: ['collect'], expanded: true, count },
    ],
  });
}
