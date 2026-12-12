import type { Sample } from '../../api/scheduling';
import { fairOfSample } from './fairShare';
import { NAMED_SLOTS, slotOf, type Palette } from './palette';

/** Plot area inside the 1256 x 360 view box (labels sit right of X1, ticks under Y0). */
export const VIEW = { width: 1256, height: 360, x0: 40, x1: 1120, top: 44, y0: 324 } as const;
/** A pause longer than this many intervals between two samples is drawn as a gap. */
export const GAP_INTERVALS = 2.5;
export const OTHER = 'Other';
/** The time ranges the chart offers, in minutes. */
export const RANGES = [15, 60] as const;
export type Range = (typeof RANGES)[number];
/** The series counts as still filling in when its first sample is this many intervals after the window start. */
const FILL_INTERVALS = 3;

export interface Band {
  key: string;
  label: string;
  color: string;
  /** The tenants the band sums; null for "Other" (every tenant without a band of its own). */
  tenant: string | null;
  selected: boolean;
}

export interface BandShape extends Band {
  /** One closed area per run of samples without a gap. */
  paths: string[];
  /** Running at the last sample, for the end label. */
  last: number;
  /** Middle of the band at the last sample, for the end label. */
  labelY: number;
}

export interface ChartModel {
  start: number;
  end: number;
  yMax: number;
  yTicks: { value: number; y: number }[];
  xTicks: { at: number; x: number; label: string }[];
  bands: BandShape[];
  gaps: { x: number; width: number }[];
  /** The selected tenant's fair share as a step line, one path per run of samples. */
  fair: string[];
  /** Fair slots of every tenant per sample (index as in `samples`). */
  fairBySample: Map<string, number>[];
  /** Running per band per sample (index as in `samples`). */
  values: number[][];
  samples: readonly Sample[];
  /** The first sample is well after the window start: the series is still filling in. */
  filling: boolean;
}

const pad2 = (n: number) => String(n).padStart(2, '0');

export function hhmm(at: number): string {
  const d = new Date(at);
  return `${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
}

/** A round axis maximum: four equal steps that reach `max`. */
export function niceMax(max: number): number {
  if (!(max > 0)) return 4;
  const bases = [1, 2, 4, 5, 8, 10, 16, 20, 25, 32, 40, 50, 64, 80];
  for (let scale = 1; scale <= 1e7; scale *= 10) {
    for (const b of bases) {
      const step = b * scale;
      if (step * 4 >= max) return step * 4;
    }
  }
  return Math.ceil(max);
}

/**
 * The bands, bottom to top: the selected tenant on the axis, then the named tenants in colour order,
 * then "Other" for everything else. Only tenants that ran something in the window get a band.
 */
export function chartBands(samples: readonly Sample[], palette: Palette, selected: string | null): Band[] {
  const ran = new Set<string>();
  for (const s of samples) for (const t of s.tenants) if (t.running > 0) ran.add(t.tenant);
  const bands: Band[] = [];
  if (selected && (ran.has(selected) || slotOf(palette, selected))) {
    const slot = slotOf(palette, selected);
    bands.push({ key: `t:${selected}`, label: selected, color: slot ? `var(--fy-${slot})` : 'var(--fy-t-idle)', tenant: selected, selected: true });
  }
  const named = Object.entries(palette)
    .filter(([tenant]) => tenant !== selected)
    .sort((a, b) => NAMED_SLOTS.indexOf(a[1]) - NAMED_SLOTS.indexOf(b[1]));
  for (const [tenant, slot] of named) {
    if (!ran.has(tenant)) continue;
    bands.push({ key: `t:${tenant}`, label: tenant, color: `var(--fy-${slot})`, tenant, selected: false });
  }
  const own = new Set(bands.map((b) => b.tenant));
  if ([...ran].some((t) => !own.has(t))) bands.push({ key: 'other', label: OTHER, color: 'var(--fy-t-idle)', tenant: null, selected: false });
  return bands;
}

function bandValue(sample: Sample, band: Band, own: ReadonlySet<string | null>): number {
  let v = 0;
  for (const t of sample.tenants) {
    if (band.tenant === null ? !own.has(t.tenant) : t.tenant === band.tenant) v += t.running;
  }
  return v;
}

export function buildChart(input: {
  samples: readonly Sample[];
  palette: Palette;
  selected: string | null;
  minutes: number;
  intervalMillis: number;
  now: number;
}): ChartModel {
  const { palette, selected, minutes, intervalMillis, now } = input;
  const end = Math.max(now, input.samples.length ? (input.samples[input.samples.length - 1]?.at ?? now) : now);
  const start = end - minutes * 60_000;
  const samples = input.samples.filter((s) => s.at >= start - intervalMillis && s.at <= end);
  const bands = chartBands(samples, palette, selected);
  const own = new Set(bands.map((b) => b.tenant).filter((t) => t !== null));
  const values = samples.map((s) => bands.map((b) => bandValue(s, b, own)));
  const fairBySample = samples.map(fairOfSample);

  const maxTotal = Math.max(0, ...values.map((v) => v.reduce((a, b) => a + b, 0)), ...samples.map((s) => s.runningTotal));
  const fairMax = selected ? Math.max(0, ...fairBySample.map((f) => f.get(selected) ?? 0)) : 0;
  const yMax = niceMax(Math.max(maxTotal, fairMax));
  const span = Math.max(1, end - start);
  const x = (at: number) => VIEW.x0 + (Math.min(Math.max(at, start), end) - start) / span * (VIEW.x1 - VIEW.x0);
  const y = (v: number) => VIEW.y0 - (v / yMax) * (VIEW.y0 - VIEW.top);

  // Runs of samples without a gap; a sample holds its value until the next one (or one interval).
  const runs: number[][] = [];
  const gaps: { x: number; width: number }[] = [];
  samples.forEach((s, i) => {
    const prev = samples[i - 1];
    if (!prev || s.at - prev.at > GAP_INTERVALS * intervalMillis) {
      if (prev) {
        const gx = x(prev.at + intervalMillis);
        gaps.push({ x: gx, width: Math.max(0, x(s.at) - gx) });
      }
      runs.push([i]);
    } else {
      runs[runs.length - 1]?.push(i);
    }
  });
  const until = (run: number[], k: number): number => {
    const i = run[k] ?? 0;
    const next = run[k + 1];
    const s = samples[i];
    if (!s) return start;
    return next !== undefined ? (samples[next]?.at ?? s.at) : Math.min(end, s.at + intervalMillis);
  };

  const shapes: BandShape[] = bands.map((band, b) => {
    const paths: string[] = [];
    for (const run of runs) {
      const top: string[] = [];
      const bottom: string[] = [];
      run.forEach((i, k) => {
        const row = values[i] ?? [];
        const below = row.slice(0, b).reduce((a, v) => a + v, 0);
        const above = below + (row[b] ?? 0);
        const x0 = x(samples[i]?.at ?? start).toFixed(1);
        const x1 = x(until(run, k)).toFixed(1);
        top.push(`${x0} ${y(above).toFixed(1)}`, `${x1} ${y(above).toFixed(1)}`);
        bottom.push(`${x0} ${y(below).toFixed(1)}`, `${x1} ${y(below).toFixed(1)}`);
      });
      if (top.length) paths.push(`M${top.join('L')}L${bottom.reverse().join('L')}Z`);
    }
    const lastRow = values[values.length - 1] ?? [];
    const below = lastRow.slice(0, b).reduce((a, v) => a + v, 0);
    const last = lastRow[b] ?? 0;
    return { ...band, paths, last, labelY: y(below + last / 2) };
  });

  // End labels at least 18 units apart, from the axis up.
  let floor = VIEW.y0 + 18;
  for (const shape of shapes) {
    shape.labelY = Math.min(shape.labelY, floor - 18);
    floor = shape.labelY;
  }

  const fair: string[] = [];
  if (selected) {
    for (const run of runs) {
      const parts: string[] = [];
      run.forEach((i, k) => {
        const f = y(fairBySample[i]?.get(selected) ?? 0).toFixed(1);
        const x0 = x(samples[i]?.at ?? start).toFixed(1);
        const x1 = x(until(run, k)).toFixed(1);
        parts.push(k === 0 ? `M${x0} ${f}H${x1}` : `V${f}H${x1}`);
      });
      if (parts.length) fair.push(parts.join(''));
    }
  }

  const step = yMax / 4;
  const yTicks = [0, 1, 2, 3, 4].map((k) => ({ value: k * step, y: y(k * step) }));
  const tickMinutes = minutes >= 60 ? 10 : minutes >= 30 ? 5 : minutes >= 15 ? 5 : 1;
  const tickMs = tickMinutes * 60_000;
  const xTicks: ChartModel['xTicks'] = [];
  const offset = new Date(start).getTimezoneOffset() * 60_000;
  for (let at = Math.ceil((start - offset) / tickMs) * tickMs + offset; at <= end; at += tickMs) {
    xTicks.push({ at, x: x(at), label: hhmm(at) });
  }

  const first = samples[0];
  const filling = !!first && first.at - start > FILL_INTERVALS * intervalMillis;

  return { start, end, yMax, yTicks, xTicks, bands: shapes, gaps, fair, fairBySample, values, samples, filling };
}

/** The sample shown for a pointer at `at`: the last one at or before it (a sample holds until the next). */
export function sampleIndexAt(samples: readonly { at: number }[], at: number): number {
  let lo = 0;
  let hi = samples.length - 1;
  if (hi < 0) return -1;
  if (at <= (samples[0]?.at ?? 0)) return 0;
  while (lo < hi) {
    const mid = Math.ceil((lo + hi) / 2);
    if ((samples[mid]?.at ?? 0) <= at) lo = mid;
    else hi = mid - 1;
  }
  return lo;
}

export function xOf(model: Pick<ChartModel, 'start' | 'end'>, at: number): number {
  const span = Math.max(1, model.end - model.start);
  return VIEW.x0 + (Math.min(Math.max(at, model.start), model.end) - model.start) / span * (VIEW.x1 - VIEW.x0);
}

export function yOf(model: Pick<ChartModel, 'yMax'>, v: number): number {
  return VIEW.y0 - (v / model.yMax) * (VIEW.y0 - VIEW.top);
}

/** Fair slots of a band at one sample: its tenant's, or the sum of every tenant "Other" holds. */
export function bandFair(model: ChartModel, index: number, band: Band): number {
  const fair = model.fairBySample[index];
  if (!fair) return 0;
  if (band.tenant !== null) return fair.get(band.tenant) ?? 0;
  const own = new Set(model.bands.map((b) => b.tenant));
  let sum = 0;
  for (const [tenant, v] of fair) if (!own.has(tenant)) sum += v;
  return sum;
}
