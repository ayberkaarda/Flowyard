import { describe, expect, it } from 'vitest';
import { toOverview, toSeries, type Sample } from '../../api/scheduling';
import { buildChart, chartBands, niceMax, sampleIndexAt, OTHER } from './chart';
import { fairOfSample, waterFill } from './fairShare';
import { assignPalette, rankTenants, tenantColor } from './palette';
import { runAgainScheduling } from './resolve';
import {
  chartHeadline,
  formatCount,
  formatWait,
  isStale,
  isWaiting,
  parseWeight,
  sampleAge,
  shareScale,
  tasksLeft,
  tenantRows,
  validTenant,
  weightChanges,
} from './view';

const close = (m: Map<string, number>, tenant: string) => Math.round((m.get(tenant) ?? 0) * 1000) / 1000;

describe('waterFill', () => {
  it('splits the pool by weight when every tenant has more demand than its share', () => {
    const fair = waterFill(
      [
        { tenant: 'a', weight: 3, demand: 1000 },
        { tenant: 'b', weight: 1, demand: 1000 },
      ],
      64,
    );
    expect(close(fair, 'a')).toBe(48);
    expect(close(fair, 'b')).toBe(16);
  });

  it('caps a tenant at its demand and hands the rest to the others', () => {
    const fair = waterFill(
      [
        { tenant: 'small', weight: 1, demand: 3 },
        { tenant: 'big', weight: 1, demand: 500 },
        { tenant: 'mid', weight: 2, demand: 500 },
      ],
      64,
    );
    expect(close(fair, 'small')).toBe(3);
    expect(close(fair, 'big')).toBeCloseTo(61 / 3, 3);
    expect(close(fair, 'mid')).toBeCloseTo(122 / 3, 3);
  });

  it('gives nothing to a tenant without demand and nothing at all when nothing runs', () => {
    const rows = [
      { tenant: 'idle', weight: 5, demand: 0 },
      { tenant: 'busy', weight: 1, demand: 10 },
    ];
    expect(close(waterFill(rows, 8), 'idle')).toBe(0);
    expect(close(waterFill(rows, 8), 'busy')).toBe(8);
    expect(close(waterFill(rows, 0), 'busy')).toBe(0);
  });

  it('matches the overview of the ADR example: fair slots add up to the running total', () => {
    const fair = fairOfSample({
      runningTotal: 64,
      tenants: [
        { tenant: 'billing', weight: 4, running: 28, available: 1860 },
        { tenant: 'etl', weight: 1, running: 12, available: 10000 },
        { tenant: 'build', weight: 2, running: 14, available: 37 },
        { tenant: 'crm-sync', weight: 1, running: 7, available: 412 },
        { tenant: 'report', weight: 1, running: 3, available: 140 },
      ],
    });
    const sum = [...fair.values()].reduce((a, b) => a + b, 0);
    expect(sum).toBeCloseTo(64, 6);
    expect(close(fair, 'billing')).toBeCloseTo(28.444, 2);
    expect(close(fair, 'etl')).toBeCloseTo(7.111, 2);
    expect(close(fair, 'build')).toBeCloseTo(14.222, 2);
  });
});

describe('run again', () => {
  it('keeps tenant and priority, but lets a pre-upgrade run resolve both from the definition', () => {
    expect(runAgainScheduling({ tenant: 'billing', priority: 9 })).toEqual({ tenant: 'billing', priority: 9 });
    expect(runAgainScheduling({ tenant: 'default', priority: 5 })).toEqual({});
    expect(runAgainScheduling({ tenant: null, priority: null })).toEqual({});
  });
});

describe('palette', () => {
  const t = (tenant: string, running: number, available = 0) => ({ tenant, running, available });

  it('names the five busiest tenants with work and leaves default and idle tenants grey', () => {
    const palette = assignPalette([t('a', 9), t('b', 8), t('c', 7), t('d', 6), t('e', 5), t('f', 4), t('default', 50), t('idle', 0)], null);
    expect(Object.keys(palette).sort()).toEqual(['a', 'b', 'c', 'd', 'e']);
    expect(palette.a).toBe('t1');
    expect(tenantColor(palette, 'f')).toBe('var(--fy-t-idle)');
    expect(tenantColor(palette, 'default')).toBe('var(--fy-t-idle)');
    expect(tenantColor(palette, 'a')).toBe('var(--fy-t1)');
  });

  it('keeps colours when tenants trade places and gives a freed colour to the newcomer', () => {
    const first = assignPalette([t('a', 9), t('b', 8), t('c', 7), t('d', 6), t('e', 5)], null);
    const swapped = assignPalette([t('e', 20), t('a', 1), t('b', 8), t('c', 7), t('d', 6)], first);
    expect(swapped).toEqual(first);
    const replaced = assignPalette([t('a', 9), t('b', 8), t('c', 7), t('d', 6), t('x', 50), t('e', 0)], first);
    expect(replaced.x).toBe(first.e);
    expect(replaced.e).toBeUndefined();
  });

  it('keeps the colours through an idle pass', () => {
    const busy = assignPalette([t('a', 9), t('b', 8)], null);
    const idle = assignPalette([], busy);
    expect(idle).toBe(busy);
    expect(assignPalette([t('b', 3), t('a', 1)], idle)).toEqual(busy);
  });

  it('treats prototype names as plain tenants', () => {
    const palette = assignPalette([t('constructor', 3)], null);
    expect(palette.constructor).toBe('t1');
    expect(tenantColor(assignPalette([], null), 'toString')).toBe('var(--fy-t-idle)');
  });

  it('ranks by running, then available, then name', () => {
    expect(rankTenants([t('b', 1, 5), t('a', 1, 5), t('c', 2), t('d', 1, 9)]).map((x) => x.tenant)).toEqual(['c', 'd', 'a', 'b']);
  });
});

describe('overview and table', () => {
  const overview = toOverview({
    sampledAt: '2026-12-10T10:00:05.123Z',
    sampleAgeMillis: 1200,
    sampleIntervalMillis: 5000,
    readyCountCap: 10000,
    runningTotal: 64,
    tenants: [
      { tenant: 'etl', weight: 1, description: null, running: 12, available: 10000, availableCapped: true, delayed: 0, delayedCapped: false, oldestWaitMillis: 3_000_000, fairSlots: 7.1, fairShare: 0.111, actualShare: 0.1875, lanes: [{ priority: 5, available: 10000, capped: true }] },
      { tenant: 'report', weight: 1, description: null, running: 3, available: 140, availableCapped: false, delayed: 0, delayedCapped: false, oldestWaitMillis: 12_000, fairSlots: 7.1, fairShare: 0.111, actualShare: 0.047, lanes: [{ priority: 1, available: 40, capped: false }, { priority: 9, available: 100, capped: false }] },
      { tenant: 'billing', weight: 4, description: 'Invoices', running: 28, available: 1860, availableCapped: false, delayed: 0, delayedCapped: false, oldestWaitMillis: 400, fairSlots: 28.4, fairShare: 0.444, actualShare: 0.4375, lanes: [] },
    ],
  });

  it('reads the overview, lanes highest priority first', () => {
    expect(overview.tenants.find((x) => x.tenant === 'report')?.lanes.map((l) => l.priority)).toEqual([9, 1]);
    expect(overview.palette.billing).toBe('t1');
  });

  it('flags a tenant as waiting only when its oldest task is over 10 s old and it is below its share in whole slots', () => {
    expect(isWaiting({ running: 3, fairSlots: 7.1, oldestWaitMillis: 12_000 })).toBe(true);
    expect(isWaiting({ running: 7, fairSlots: 7.1, oldestWaitMillis: 60_000 })).toBe(false);
    expect(isWaiting({ running: 3, fairSlots: 7.1, oldestWaitMillis: 9_000 })).toBe(false);
    expect(isWaiting({ running: 12, fairSlots: 7.1, oldestWaitMillis: 3_000_000 })).toBe(false);
  });

  it('lists tenants busiest first, then stored weights without work', () => {
    const rows = tenantRows(overview, [
      { tenant: 'ml-train', weight: 3, description: 'GPU', createdAt: null, updatedAt: null },
      { tenant: 'billing', weight: 4, description: 'Invoices', createdAt: null, updatedAt: null },
    ]);
    expect(rows.map((r) => r.tenant)).toEqual(['billing', 'etl', 'report', 'ml-train']);
    expect(rows.find((r) => r.tenant === 'report')?.waiting).toBe(true);
    expect(rows.find((r) => r.tenant === 'etl')?.above).toBe(true);
    expect(rows.find((r) => r.tenant === 'ml-train')).toMatchObject({ idle: true, stored: true, view: null });
    expect(rows.find((r) => r.tenant === 'etl')?.stored).toBe(false);
  });

  it('counts a tenant whose tasks all wait out a retry backoff as having work', () => {
    const delayedOnly = toOverview({
      ...overview,
      tenants: [{ tenant: 'retrying', weight: 1, running: 0, available: 0, delayed: 4, delayedCapped: false, oldestWaitMillis: null, fairSlots: 0, fairShare: 0, actualShare: 0, lanes: [] }],
    });
    const rows = tenantRows(delayedOnly, [{ tenant: 'retrying', weight: 2, description: null, createdAt: null, updatedAt: null }]);
    expect(rows).toHaveLength(1);
    expect(rows[0]).toMatchObject({ tenant: 'retrying', idle: false, waiting: false });
    // No colour: the palette goes by running and available only.
    expect(delayedOnly.palette.retrying).toBeUndefined();
  });

  it('scales the share bar to the largest share, in quarters', () => {
    expect(shareScale(overview.tenants)).toBe(0.5);
    expect(shareScale([])).toBe(0.25);
    expect(shareScale([{ actualShare: 1, fairShare: 1 }])).toBe(1);
  });

  it('formats counts, waits and the sample age', () => {
    expect(formatCount(10000, true)).toBe('10,000+');
    expect(formatCount(37)).toBe('37');
    expect(formatWait(400)).toBe('0.4 s');
    expect(formatWait(12_000)).toBe('12 s');
    expect(formatWait(3_000_000)).toBe('50 min');
    expect(formatWait(null)).toBe('—');
    expect(sampleAge(overview, 1000, 4000)).toBe(4200);
    expect(isStale(16_000, 5000)).toBe(true);
    expect(isStale(14_000, 5000)).toBe(false);
    expect(isStale(null, 5000)).toBe(false);
  });

  it('checks weights and tenant keys like the API', () => {
    expect(parseWeight('3')).toBe(3);
    expect(parseWeight(' 100 ')).toBe(100);
    expect(parseWeight('140')).toBeNull();
    expect(parseWeight('0')).toBeNull();
    expect(parseWeight('2.5')).toBeNull();
    expect(validTenant('ml-eval')).toBe(true);
    expect(validTenant('-x')).toBe(false);
    expect(validTenant('a'.repeat(101))).toBe(false);
  });

  it('counts the tasks a run has left', () => {
    expect(tasksLeft({ SUCCEEDED: 3, RUNNING: 2, READY: 5, DEAD: 1, PENDING: 4 })).toBe(11);
  });
});

const sample = (at: number, tenants: [string, number, number, number?][]): Sample => ({
  ts: new Date(at).toISOString(),
  at,
  runningTotal: tenants.reduce((a, t) => a + t[1], 0),
  tenants: tenants.map(([tenant, running, available, weight]) => ({ tenant, running, available, weight: weight ?? 1, delayed: 0, oldestWaitMillis: null })),
});

describe('chart', () => {
  const T0 = Date.UTC(2026, 11, 10, 14, 0, 0);
  const at = (s: number) => T0 + s * 1000;

  it('puts the selected tenant on the axis, named tenants next and the rest under Other', () => {
    const samples = [sample(at(0), [['a', 4, 9], ['b', 2, 9], ['c', 1, 1], ['d', 1, 0]])];
    const palette = assignPalette([{ tenant: 'a', running: 4, available: 9 }, { tenant: 'b', running: 2, available: 9 }], null);
    const bands = chartBands(samples, palette, 'b');
    expect(bands.map((b) => b.label)).toEqual(['b', 'a', OTHER]);
    expect(bands[0]?.selected).toBe(true);
  });

  it('stacks the bands, breaks them at a gap and draws the fair share as a step line', () => {
    const samples = [
      sample(at(0), [['a', 4, 100, 3], ['b', 4, 100]]),
      sample(at(5), [['a', 5, 100, 3], ['b', 3, 100]]),
      // The sampler stopped for a minute.
      sample(at(65), [['a', 6, 100, 3], ['b', 2, 100]]),
    ];
    const palette = assignPalette([{ tenant: 'a', running: 6, available: 100 }, { tenant: 'b', running: 2, available: 100 }], null);
    const model = buildChart({ samples, palette, selected: 'a', minutes: 15, intervalMillis: 5000, now: at(70) });
    expect(model.gaps).toHaveLength(1);
    expect(model.bands[0]?.paths).toHaveLength(2);
    expect(model.fair).toHaveLength(2);
    expect(model.fairBySample[0]?.get('a')).toBeCloseTo(6, 6);
    expect(model.values.map((v) => v[0])).toEqual([4, 5, 6]);
    expect(model.yMax).toBe(8);
    expect(model.xTicks.length).toBeGreaterThan(0);
    expect(model.filling).toBe(true);
  });

  it('draws an idle pass as zero, not as a gap', () => {
    const samples = [sample(at(0), [['a', 4, 9]]), { ...sample(at(5), []), runningTotal: 0 }, sample(at(10), [['a', 2, 9]])];
    const palette = assignPalette([{ tenant: 'a', running: 4, available: 9 }], null);
    const model = buildChart({ samples, palette, selected: 'a', minutes: 15, intervalMillis: 5000, now: at(12) });
    expect(model.gaps).toHaveLength(0);
    expect(model.values.map((v) => v[0])).toEqual([4, 0, 2]);
    expect(model.fairBySample[1]?.get('a') ?? 0).toBe(0);
    expect(model.bands[0]?.paths).toHaveLength(1);
  });

  it('finds the sample under the pointer and rounds the axis', () => {
    const list = [{ at: 0 }, { at: 5 }, { at: 10 }];
    expect(sampleIndexAt(list, -3)).toBe(0);
    expect(sampleIndexAt(list, 7)).toBe(1);
    expect(sampleIndexAt(list, 99)).toBe(2);
    expect(sampleIndexAt([], 1)).toBe(-1);
    expect(niceMax(64)).toBe(64);
    expect(niceMax(61)).toBe(64);
    expect(niceMax(0)).toBe(4);
  });

  it('finds weight changes in the series and says them over the chart', () => {
    const series = toSeries({
      sampleIntervalMillis: 5000,
      minutes: 60,
      samples: [sample(at(0), [['billing', 2, 9, 1]]), sample(at(5), [['billing', 2, 9, 4]])].map((s) => ({ ...s, at: undefined })),
    });
    const changes = weightChanges(series.samples);
    expect(changes.get('billing')).toMatchObject({ from: 1, to: 4, at: at(5) });
    const row = { tenant: 'billing', weight: 4, description: null, view: { running: 28, available: 10, fairSlots: 28.4, oldestWaitMillis: 400 } as never, waiting: false, above: false, idle: false, stored: true };
    expect(chartHeadline(row, changes.get('billing'))).toMatch(/^billing's weight went from 1 to 4 at \d\d:\d\d; billing holds its fair share\.$/);
    expect(chartHeadline(undefined, undefined)).toBe('Running tasks per tenant.');
    const delayed = { ...row, view: { running: 0, available: 0, delayed: 4, fairSlots: 0, oldestWaitMillis: null } as never };
    expect(chartHeadline(delayed, undefined)).toBe("billing's tasks are all delayed, waiting out a retry backoff.");
  });
});
