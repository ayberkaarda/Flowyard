import { render, screen, within } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import { ClaimPlanView } from './ClaimPlanView';
import { flattenPlan, formatMs, toClaimPlan } from './plan';

/** What Postgres answers for the claim's row selection with the partial index in place. */
const INDEX_PLAN = [
  {
    Plan: {
      'Node Type': 'Limit',
      'Plan Rows': 1,
      'Actual Rows': 1,
      'Actual Loops': 1,
      'Actual Startup Time': 0.041,
      'Actual Total Time': 0.043,
      'Shared Hit Blocks': 4,
      'Shared Read Blocks': 0,
      Plans: [
        {
          'Node Type': 'LockRows',
          'Parent Relationship': 'Outer',
          'Plan Rows': 1,
          'Actual Rows': 1,
          'Actual Loops': 1,
          'Actual Total Time': 0.042,
          'Shared Hit Blocks': 4,
          'Shared Read Blocks': 0,
          Plans: [
            {
              'Node Type': 'Index Scan',
              'Parent Relationship': 'Outer',
              'Relation Name': 'task_instance',
              Alias: 'task_instance',
              'Index Name': 'ix_task_instance_ready',
              'Index Cond': '(available_at <= now())',
              'Plan Rows': 120,
              'Actual Rows': 1,
              'Actual Loops': 1,
              'Actual Total Time': 0.021,
              'Shared Hit Blocks': 3,
              'Shared Read Blocks': 1,
            },
          ],
        },
      ],
    },
    'Planning Time': 0.183,
    'Execution Time': 0.067,
  },
];

const SEQ_PLAN = [
  {
    Plan: {
      'Node Type': 'Limit',
      Plans: [
        {
          'Node Type': 'Seq Scan',
          'Relation Name': 'task_instance',
          Filter: "((state)::text = 'READY'::text)",
          'Rows Removed by Filter': 4800,
          'Plan Rows': 1,
          'Actual Rows': 1,
        },
      ],
    },
  },
];

const SQL = "SELECT id FROM task_instance\nWHERE state = 'READY' AND available_at <= now()\nORDER BY available_at\nLIMIT :limit\nFOR UPDATE SKIP LOCKED";

describe('claim plan', () => {
  it('reads the EXPLAIN JSON into a tree with timing, rows and buffers', () => {
    const plan = toClaimPlan({ usesPartialIndex: true, readyCount: 120, plan: INDEX_PLAN, sql: SQL });
    expect(plan.planningMs).toBe(0.183);
    expect(plan.executionMs).toBe(0.067);
    expect(plan.indexName).toBe('ix_task_instance_ready');
    const rows = flattenPlan(plan.root);
    expect(rows.map((r) => [r.node.nodeType, r.depth])).toEqual([
      ['Limit', 0],
      ['LockRows', 1],
      ['Index Scan', 2],
    ]);
    expect(rows[2]?.node).toMatchObject({ relation: 'task_instance', condition: '(available_at <= now())', planRows: 120, actualRows: 1, sharedRead: 1 });
  });

  it('accepts the plan as text or as one element, and works the flag out when the API leaves it out', () => {
    expect(toClaimPlan({ plan: JSON.stringify(INDEX_PLAN) }).usesPartialIndex).toBe(true);
    expect(toClaimPlan({ plan: INDEX_PLAN[0] }).usesPartialIndex).toBe(true);
    expect(toClaimPlan({ plan: SEQ_PLAN }).usesPartialIndex).toBe(false);
    expect(toClaimPlan({ plan: 'not json' }).root).toBeNull();
  });

  it('trusts the API flag over its own reading', () => {
    expect(toClaimPlan({ usesPartialIndex: false, plan: INDEX_PLAN }).usesPartialIndex).toBe(false);
  });

  it('formats milliseconds for the plan table', () => {
    expect(formatMs(0.0434)).toBe('0.043 ms');
    expect(formatMs(4.2)).toBe('4.20 ms');
    expect(formatMs(1204.4)).toBe('1,204 ms');
    expect(formatMs(null)).toBe('—');
  });
});

describe('claim plan view', () => {
  it('says yes with the partial index badge and draws every step of the plan', () => {
    render(<ClaimPlanView plan={toClaimPlan({ usesPartialIndex: true, readyCount: 120, plan: INDEX_PLAN, sql: SQL })} />);
    expect(screen.getByText('Yes.')).toBeInTheDocument();
    expect(screen.getByTestId('partial-index-badge')).toHaveTextContent('Uses partial index ix_task_instance_ready');
    const table = screen.getByRole('table', { name: 'Query plan' });
    const body = within(table).getAllByRole('row').slice(1);
    expect(body.map((r) => r.getAttribute('data-node-type'))).toEqual(['Limit', 'LockRows', 'Index Scan']);
    const scan = body[2];
    if (!scan) throw new Error('no scan row');
    expect(scan).toHaveClass('pt__row--hit');
    expect(scan).toHaveTextContent('using ix_task_instance_ready');
    expect(scan).toHaveTextContent('0.021 ms');
    expect(scan).toHaveTextContent('3 hit · 1 read');
    expect(scan).toHaveTextContent('120 / 1');
    expect(screen.getByRole('region', { name: 'Claim SQL' })).toHaveTextContent('FOR UPDATE SKIP LOCKED');
    expect(screen.getByText(/planned in 0.183 ms · ran in 0.067 ms/)).toBeInTheDocument();
  });

  it('says no and names the scan the planner chose instead', () => {
    render(<ClaimPlanView plan={toClaimPlan({ plan: SEQ_PLAN })} />);
    expect(screen.getByText('No.')).toBeInTheDocument();
    expect(screen.getByTestId('partial-index-badge')).toHaveTextContent('Not using ix_task_instance_ready');
    expect(screen.getByText(/The planner chose a Seq Scan/)).toHaveTextContent('The planner chose a Seq Scan on task_instance instead of ix_task_instance_ready.');
    expect(screen.getByText(/removed 4,800/)).toBeInTheDocument();
    // No SQL from the API: no empty card.
    expect(screen.queryByRole('region', { name: 'Claim SQL' })).not.toBeInTheDocument();
  });
});
