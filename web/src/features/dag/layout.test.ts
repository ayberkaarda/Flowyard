import { describe, expect, it } from 'vitest';
import { DEMO_DAG } from './demoDag';
import { NODE_WIDTH, layoutDag } from './layout';
import { TASK_STATES } from '../../domain/taskState';

describe('layoutDag', () => {
  const { nodes, edges } = layoutDag(DEMO_DAG);
  const byId = new Map(nodes.map((n) => [n.id, n]));

  function nodeAt(id: string) {
    const node = byId.get(id);
    if (!node) throw new Error(`No node laid out for ${id}`);
    return node;
  }

  it('emits one node per task and one edge per dependency', () => {
    expect(nodes).toHaveLength(DEMO_DAG.tasks.length);
    expect(edges).toHaveLength(DEMO_DAG.edges.length);
  });

  it('places every child strictly to the right of its parents (left-to-right ranks)', () => {
    for (const edge of DEMO_DAG.edges) {
      const parent = nodeAt(edge.parent);
      const child = nodeAt(edge.child);
      expect(child.position.x).toBeGreaterThanOrEqual(parent.position.x + NODE_WIDTH);
    }
  });

  it('puts every root task in the first column, starting at the origin', () => {
    const children = new Set(DEMO_DAG.edges.map((e) => e.child));
    const roots = DEMO_DAG.tasks.filter((t) => !children.has(t.key));
    expect(roots.length).toBeGreaterThan(1);
    for (const root of roots) {
      expect(nodeAt(root.key).position.x).toBe(0);
    }
    expect(Math.min(...nodes.map((n) => n.position.y))).toBe(0);
  });

  it('does not overlap nodes that share a rank', () => {
    const sorted = [...nodes].sort((a, b) => a.position.x - b.position.x || a.position.y - b.position.y);
    for (const [i, cur] of sorted.entries()) {
      const prev = sorted[i - 1];
      if (prev && prev.position.x === cur.position.x) {
        expect(cur.position.y - prev.position.y).toBeGreaterThanOrEqual(prev.height ?? 0);
      }
    }
  });

  it('animates only edges feeding a running task from a satisfied parent', () => {
    const animated = edges.filter((e) => e.animated).map((e) => e.id);
    expect(animated).toEqual(['clean.orders->join.customers', 'extract.customers->join.customers']);
  });

  it('demo graph exercises every task state', () => {
    const present = new Set(DEMO_DAG.tasks.map((t) => t.state));
    expect([...present].sort()).toEqual([...TASK_STATES].sort());
  });
});
