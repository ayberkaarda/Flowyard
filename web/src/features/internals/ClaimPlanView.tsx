import { Fragment, type ReactNode } from 'react';
import { StateGlyph } from '../../components/icons';
import { clock } from '../../domain/format';
import { flattenPlan, formatMs, PARTIAL_INDEX, walk, type ClaimPlan, type PlanNode } from './plan';

const KEYWORDS =
  /\b(WITH|AS|MATERIALIZED|SELECT|FROM|WHERE|AND|OR|NOT|ORDER|BY|LIMIT|FOR|UPDATE|SKIP|LOCKED|SET|RETURNING|IN|IS|NULL|JOIN|ON|ASC|DESC|EXPLAIN|ANALYZE|BUFFERS|FORMAT|JSON|now|interval)\b/g;

/** Light SQL colouring: keywords, quoted strings and bind parameters. */
function highlightSql(line: string): ReactNode[] {
  const out: ReactNode[] = [];
  const token = /('[^']*')|(:[a-zA-Z_]\w*|\$\d+)/g;
  let last = 0;
  const pushPlain = (text: string, key: string) => {
    let i = 0;
    let m: RegExpExecArray | null;
    KEYWORDS.lastIndex = 0;
    while ((m = KEYWORDS.exec(text)) !== null) {
      if (m.index > i) out.push(text.slice(i, m.index));
      out.push(
        <span key={`${key}-k${m.index}`} className="k">
          {m[0]}
        </span>,
      );
      i = m.index + m[0].length;
    }
    if (i < text.length) out.push(text.slice(i));
  };
  let m: RegExpExecArray | null;
  while ((m = token.exec(line)) !== null) {
    if (m.index > last) pushPlain(line.slice(last, m.index), `p${last}`);
    out.push(
      <span key={`t${m.index}`} className={m[1] ? 's' : 'v'}>
        {m[0]}
      </span>,
    );
    last = m.index + m[0].length;
  }
  if (last < line.length) pushPlain(line.slice(last), `p${last}`);
  return out;
}

export function SqlView({ sql }: { sql: string }) {
  const lines = sql.replace(/\s+$/, '').split('\n');
  return (
    <div className="code code--sql" role="region" aria-label="Claim SQL" tabIndex={0}>
      {lines.map((line, index) => (
        <Fragment key={index}>
          <span className="n" aria-hidden="true">
            {index + 1}
          </span>
          <span className="l">{highlightSql(line)}</span>
        </Fragment>
      ))}
    </div>
  );
}

function count(n: number | null): string {
  return n === null ? '—' : n.toLocaleString('en-US');
}

function NodeCell({ node, depth, partial }: { node: PlanNode; depth: number; partial: boolean }) {
  return (
    <div className="pt__node" style={{ paddingLeft: depth * 28 }}>
      {depth > 0 && <span className="pt__elbow" aria-hidden="true" style={{ left: depth * 28 - 18 }} />}
      <div className="pt__body">
        <b className="pt__type">{node.nodeType}</b>
        {(node.relation || node.indexName) && (
          <div className="pt__meta">
            {node.relation && (
              <span>
                on <span className="mono">{node.relation}</span>
              </span>
            )}
            {node.indexName && (
              <span className={`pt__index${partial ? ' pt__index--hit' : ''}`}>
                using <span className="mono">{node.indexName}</span>
              </span>
            )}
          </div>
        )}
        {node.condition && <div className="pt__cond mono">{node.condition}</div>}
        {node.filter && (
          <div className="pt__cond mono">
            Filter: {node.filter}
            {node.rowsRemovedByFilter ? ` (removed ${count(node.rowsRemovedByFilter)})` : ''}
          </div>
        )}
      </div>
    </div>
  );
}

export function PlanTree({ root, partialIndex }: { root: PlanNode | null; partialIndex: string }) {
  const rows = flattenPlan(root);
  if (rows.length === 0) return <p className="muted">The API sent no plan.</p>;
  return (
    <div className="table-wrap">
      <table className="pt" aria-label="Query plan">
        <thead>
          <tr>
            <th scope="col">Step</th>
            <th scope="col" className="num">
              Rows, est. / actual
            </th>
            <th scope="col" className="num">
              Time
            </th>
            <th scope="col" className="num">
              Buffers
            </th>
          </tr>
        </thead>
        <tbody>
          {rows.map(({ node, depth, path }) => {
            const partial = node.indexName === partialIndex;
            return (
              <tr key={path} className={partial ? 'pt__row--hit' : undefined} data-node-type={node.nodeType}>
                <td>
                  <NodeCell node={node} depth={depth} partial={partial} />
                </td>
                <td className="num">
                  <span className="muted">{count(node.planRows)}</span>
                  <span className="faint"> / </span>
                  <span>{count(node.actualRows)}</span>
                  {node.loops !== null && node.loops > 1 && <span className="faint"> × {node.loops}</span>}
                </td>
                <td className="num">{formatMs(node.totalMs)}</td>
                <td className="num">
                  {node.sharedHit === null && node.sharedRead === null ? (
                    '—'
                  ) : (
                    <>
                      {count(node.sharedHit ?? 0)} hit<span className="faint"> · </span>
                      {count(node.sharedRead ?? 0)} read
                    </>
                  )}
                </td>
              </tr>
            );
          })}
        </tbody>
      </table>
    </div>
  );
}

/** The scan the claim actually used on task_instance, for the "no" explanation. */
function scanOnTasks(root: PlanNode | null): PlanNode | null {
  let hit: PlanNode | null = null;
  walk(root, (n) => {
    if (!hit && n.relation === 'task_instance') hit = n;
  });
  return hit;
}

export function Verdict({ plan, action }: { plan: ClaimPlan; action?: ReactNode }) {
  const index = plan.indexName && plan.usesPartialIndex ? plan.indexName : PARTIAL_INDEX;
  const yes = plan.usesPartialIndex;
  const scan = scanOnTasks(plan.root);
  const instead = scan ? (
    <>
      {/^[AEIOU]/.test(scan.nodeType) ? 'an' : 'a'} {scan.nodeType}
      {scan.indexName && (
        <>
          {' '}
          using <span className="mono">{scan.indexName}</span>
        </>
      )}{' '}
      on <span className="mono">task_instance</span>
    </>
  ) : (
    'another path'
  );
  return (
    <section className={`stage verdict ${yes ? 'verdict--yes' : 'verdict--no'}`} aria-label="Verdict">
      <div className="verdict__answer">
        <span className={`dot verdict__disc s-${yes ? 'succeeded' : 'retry'}`} aria-hidden="true">
          <StateGlyph state={yes ? 'succeeded' : 'dead'} size={34} strokeWidth={2.4} />
        </span>
        <span className="disp verdict__word">{yes ? 'Yes.' : 'No.'}</span>
      </div>
      <div className="verdict__text">
        <span className={`chip s-${yes ? 'succeeded' : 'retry'}`} data-testid="partial-index-badge">
          <StateGlyph state={yes ? 'succeeded' : 'retry'} size={16} />
          {yes ? `Uses partial index ${index}` : `Not using ${index}`}
        </span>
        <p>
          {yes ? (
            <>
              The claim reads <span className="mono">{index}</span>, the partial index over READY tasks, so it touches only rows
              that can be claimed, however much finished history the table holds.
            </>
          ) : (
            <>
              The planner chose {instead} instead of <span className="mono">{index}</span>. On a small table that can be the cheaper
              path; as finished history grows, every claim would read past it.
            </>
          )}
        </p>
      </div>
      {action && <div className="verdict__action">{action}</div>}
    </section>
  );
}

export function ClaimPlanView({ plan, refresh }: { plan: ClaimPlan; refresh?: ReactNode }) {
  const partial = plan.indexName ?? PARTIAL_INDEX;
  return (
    <>
      <Verdict plan={plan} action={refresh} />
      <div className="split internals-split">
        <section className="card plan-card" aria-labelledby="plan-title">
          <div className="plan-card__head">
            <h2 id="plan-title" className="disp">
              The plan
            </h2>
            <span className="muted">
              EXPLAIN ANALYZE, BUFFERS
              {plan.planningMs !== null && <> · planned in {formatMs(plan.planningMs)}</>}
              {plan.executionMs !== null && <> · ran in {formatMs(plan.executionMs)}</>}
            </span>
          </div>
          <PlanTree root={plan.root} partialIndex={partial} />
        </section>
        {plan.sql && (
          <section className="card sql-card" aria-labelledby="sql-title">
            <div className="plan-card__head">
              <h2 id="sql-title" className="disp">
                The claim
              </h2>
              <span className="muted">What every worker runs, a batch at a time</span>
            </div>
            <SqlView sql={plan.sql} />
          </section>
        )}
      </div>
      <p className="internals-foot">
        {plan.capturedAt ? `Captured ${clock(plan.capturedAt)}` : 'Captured just now'} inside a transaction that was rolled back, with a
        limit of one: nothing was claimed or kept locked.
      </p>
    </>
  );
}
