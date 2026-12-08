import { describe, expect, it } from 'vitest';
import etl from '../../test/fixtures/etl-15.json';
import { COLUMN_STEP, DISC, PAD_X, ROW_STEP, edgeKind, edgePath, layoutMetro } from './layout';

const keys = etl.tasks.map((t) => t.key);
const edges = etl.tasks.flatMap((t) => ('dependsOn' in t ? (t.dependsOn ?? []) : []).map((parent) => ({ parent, child: t.key })));

describe('layoutMetro', () => {
  const layout = layoutMetro(keys, edges);
  const at = (key: string) => {
    const p = layout.centers.get(key);
    if (!p) throw new Error(`no position for ${key}`);
    return p;
  };

  it('places every task', () => {
    expect(layout.centers.size).toBe(keys.length);
  });

  it('runs left to right: every child sits at least one column right of each parent', () => {
    for (const e of edges) expect(at(e.child).x - at(e.parent).x).toBeGreaterThanOrEqual(COLUMN_STEP);
  });

  it('keeps every root in the first column', () => {
    for (const root of ['extract-orders', 'extract-customers', 'extract-products']) expect(at(root).x).toBe(PAD_X);
  });

  it('snaps stops to the column grid', () => {
    for (const p of layout.centers.values()) expect((p.x - PAD_X) % COLUMN_STEP).toBe(0);
  });

  it('never stacks two stops on top of each other in a column', () => {
    const byColumn = new Map<number, number[]>();
    for (const p of layout.centers.values()) byColumn.set(p.x, [...(byColumn.get(p.x) ?? []), p.y]);
    for (const ys of byColumn.values()) {
      const sorted = ys.sort((a, b) => a - b);
      for (let i = 1; i < sorted.length; i++) expect((sorted[i] ?? 0) - (sorted[i - 1] ?? 0)).toBeGreaterThanOrEqual(ROW_STEP - 1);
    }
  });

  it('sizes the canvas to the content with room for labels', () => {
    const xs = [...layout.centers.values()].map((p) => p.x);
    expect(layout.width).toBe(Math.max(...xs) + PAD_X);
    expect(Math.min(...[...layout.centers.values()].map((p) => p.y))).toBe(DISC / 2);
  });

  it('handles an empty graph and ignores edges to unknown tasks', () => {
    expect(layoutMetro([], []).centers.size).toBe(0);
    expect(layoutMetro(['a'], [{ parent: 'ghost', child: 'a' }]).centers.get('a')).toEqual({ x: PAD_X, y: DISC / 2 });
  });
});

describe('edges', () => {
  it('is done after the parent succeeds, active into a running child, waiting otherwise', () => {
    expect(edgeKind('SUCCEEDED', 'PENDING')).toBe('done');
    expect(edgeKind('SUCCEEDED', 'RUNNING')).toBe('active');
    expect(edgeKind('RUNNING', 'PENDING')).toBe('waiting');
    expect(edgeKind('DEAD', 'UPSTREAM_FAILED')).toBe('waiting');
  });

  it('draws a horizontal S-curve with control points at the midpoint', () => {
    expect(edgePath(68, 46, 213, 170)).toBe('M 68 46 C 140.5 46, 140.5 170, 213 170');
  });
});
