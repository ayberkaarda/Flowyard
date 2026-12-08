import { arr, obj } from '../../api/normalize';

/**
 * GET /internals/claim-plan: the claim's row selection under EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON),
 * run in a transaction that is always rolled back. Postgres names its fields in words ("Node Type");
 * these readers turn them into a small tree the page can draw.
 */

export interface PlanNode {
  nodeType: string;
  relation: string | null;
  alias: string | null;
  indexName: string | null;
  /** Index Cond, Recheck Cond or Hash Cond: why the rows were picked. */
  condition: string | null;
  filter: string | null;
  rowsRemovedByFilter: number | null;
  planRows: number | null;
  actualRows: number | null;
  loops: number | null;
  /** Milliseconds per loop, as Postgres reports them. */
  startupMs: number | null;
  totalMs: number | null;
  totalCost: number | null;
  sharedHit: number | null;
  sharedRead: number | null;
  children: PlanNode[];
}

export interface ClaimPlan {
  usesPartialIndex: boolean;
  /** The partial index the claim should use (from the API, or the one the plan names). */
  indexName: string | null;
  readyCount: number | null;
  planningMs: number | null;
  executionMs: number | null;
  root: PlanNode | null;
  sql: string | null;
  capturedAt: string | null;
}

type Obj = Record<string, unknown>;

const numOrNull = (v: unknown): number | null => (typeof v === 'number' && Number.isFinite(v) ? v : null);
const strOrNull = (v: unknown): string | null => (typeof v === 'string' && v.trim() !== '' ? v : null);

function first(o: Obj, ...names: string[]): unknown {
  for (const n of names) if (o[n] !== undefined && o[n] !== null) return o[n];
  return undefined;
}

export function toPlanNode(raw: unknown): PlanNode {
  const o = obj(raw);
  return {
    nodeType: strOrNull(o['Node Type']) ?? 'Unknown',
    relation: strOrNull(o['Relation Name']),
    alias: strOrNull(o.Alias),
    indexName: strOrNull(o['Index Name']),
    condition: strOrNull(first(o, 'Index Cond', 'Recheck Cond', 'Hash Cond', 'Merge Cond', 'Join Filter')),
    filter: strOrNull(o.Filter),
    rowsRemovedByFilter: numOrNull(o['Rows Removed by Filter']),
    planRows: numOrNull(o['Plan Rows']),
    actualRows: numOrNull(o['Actual Rows']),
    loops: numOrNull(o['Actual Loops']),
    startupMs: numOrNull(o['Actual Startup Time']),
    totalMs: numOrNull(o['Actual Total Time']),
    totalCost: numOrNull(o['Total Cost']),
    sharedHit: numOrNull(o['Shared Hit Blocks']),
    sharedRead: numOrNull(o['Shared Read Blocks']),
    children: arr(o.Plans).map(toPlanNode),
  };
}

/** The plan may arrive as the EXPLAIN array, its first element, a bare node, or that JSON as text. */
function readExplain(raw: unknown): { root: PlanNode | null; planningMs: number | null; executionMs: number | null } {
  let value = raw;
  if (typeof value === 'string') {
    try {
      value = JSON.parse(value) as unknown;
    } catch {
      return { root: null, planningMs: null, executionMs: null };
    }
  }
  if (Array.isArray(value)) value = value[0];
  const o = obj(value);
  if (o.Plan !== undefined) {
    return {
      root: toPlanNode(o.Plan),
      planningMs: numOrNull(o['Planning Time']),
      executionMs: numOrNull(o['Execution Time']),
    };
  }
  if (o['Node Type'] !== undefined) return { root: toPlanNode(o), planningMs: null, executionMs: null };
  return { root: null, planningMs: null, executionMs: null };
}

export function walk(node: PlanNode | null, visit: (n: PlanNode) => void): void {
  if (!node) return;
  visit(node);
  for (const child of node.children) walk(child, visit);
}

export const PARTIAL_INDEX = 'ix_task_instance_ready';

/** True when some node of the plan scans the partial index over READY tasks. */
export function scansPartialIndex(root: PlanNode | null, indexName: string = PARTIAL_INDEX): boolean {
  let hit = false;
  walk(root, (n) => {
    if (n.indexName === indexName && /Index/.test(n.nodeType)) hit = true;
  });
  return hit;
}

export function toClaimPlan(raw: unknown): ClaimPlan {
  const o = obj(raw);
  const explain = readExplain(first(o, 'plan', 'explain', 'queryPlan'));
  const named = strOrNull(first(o, 'indexName', 'partialIndex', 'index')) ?? strOrNull(arr(o.partialIndexes)[0]);
  let planIndex: string | null = null;
  walk(explain.root, (n) => {
    if (!planIndex && n.indexName) planIndex = n.indexName;
  });
  const indexName = named ?? planIndex;
  const flag = first(o, 'usesPartialIndex', 'usesIndex');
  return {
    usesPartialIndex: typeof flag === 'boolean' ? flag : scansPartialIndex(explain.root, named ?? PARTIAL_INDEX),
    indexName,
    readyCount: numOrNull(first(o, 'readyCount', 'readyTasks', 'ready')),
    planningMs: numOrNull(first(o, 'planningTimeMs', 'planningMs')) ?? explain.planningMs,
    executionMs: numOrNull(first(o, 'executionTimeMs', 'executionMs')) ?? explain.executionMs,
    root: explain.root,
    sql: strOrNull(first(o, 'sql', 'query', 'claimSql')),
    capturedAt: strOrNull(first(o, 'capturedAt', 'ts', 'at')),
  };
}

export interface PlanRow {
  node: PlanNode;
  depth: number;
  path: string;
}

/** Depth-first rows for drawing the tree, parents before their children. */
export function flattenPlan(root: PlanNode | null): PlanRow[] {
  const rows: PlanRow[] = [];
  const visit = (node: PlanNode, depth: number, path: string) => {
    rows.push({ node, depth, path });
    node.children.forEach((child, i) => {
      visit(child, depth + 1, `${path}.${i}`);
    });
  };
  if (root) visit(root, 0, '0');
  return rows;
}

/** 0.031 ms, 1.24 ms, 12.5 ms, 1,204 ms. */
export function formatMs(value: number | null): string {
  if (value === null) return '—';
  if (value < 1) return `${value.toFixed(3)} ms`;
  if (value < 10) return `${value.toFixed(2)} ms`;
  if (value < 100) return `${value.toFixed(1)} ms`;
  return `${Math.round(value).toLocaleString('en-US')} ms`;
}
