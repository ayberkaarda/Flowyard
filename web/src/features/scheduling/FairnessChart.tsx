import { useId, useMemo, useRef, useState, type KeyboardEvent, type PointerEvent } from 'react';
import type { Sample } from '../../api/scheduling';
import { Skeleton } from '../../components/ui';
import { clock } from '../../domain/format';
import { bandFair, buildChart, hhmm, RANGES, sampleIndexAt, VIEW, xOf, yOf, type ChartModel, type Range } from './chart';
import { tenantColor, type Palette } from './palette';
import { formatSlots, type TenantRow, type WeightChange } from './view';

function Legend({ rows, palette, selected, onSelect }: { rows: TenantRow[]; palette: Palette; selected: string | null; onSelect: (tenant: string) => void }) {
  if (rows.length === 0) return <span />;
  return (
    <div className="sc-leg" role="group" aria-label="Tenant to compare with its fair share">
      {rows.map((row) => (
        <button
          key={row.tenant}
          type="button"
          aria-pressed={row.tenant === selected}
          onClick={() => {
            onSelect(row.tenant);
          }}
        >
          <span className="tsw" style={{ background: tenantColor(palette, row.tenant) }} aria-hidden="true" />
          <b>{row.tenant}</b>
          <span>
            {row.view?.running ?? 0} · fair {formatSlots(row.view?.fairSlots ?? 0)}
          </span>
        </button>
      ))}
    </div>
  );
}

function Tip({ model, index, selected }: { model: ChartModel; index: number; selected: string | null }) {
  const sample = model.samples[index];
  if (!sample) return null;
  const left = (xOf(model, sample.at) / VIEW.width) * 100;
  const flip = left > 62;
  const row = model.values[index] ?? [];
  return (
    <>
      <div className="sc-xh" style={{ left: `${left}%`, top: `${(VIEW.top / VIEW.height) * 100}%`, height: `${((VIEW.y0 - VIEW.top) / VIEW.height) * 100}%` }} aria-hidden="true" />
      <div className="sc-tip" style={{ left: flip ? `calc(${left}% - 258px)` : `calc(${left}% + 14px)`, top: 40 }} role="status" aria-label={`Sample at ${clock(sample.at)}`}>
        <span className="sc-tip__head">
          <b>{clock(sample.at)}</b>
          <span className="sc-sub">{sample.runningTotal} running</span>
        </span>
        {model.bands.map((band, b) => (
          <div key={band.key} className={`sc-tip__r${band.tenant !== null && band.tenant === selected ? ' sc-tip__r--hi' : ''}`}>
            <span className="tsw" style={{ background: band.color }} aria-hidden="true" />
            <span>{band.label}</span>
            <span>{row[b] ?? 0}</span>
            <span>fair {formatSlots(bandFair(model, index, band))}</span>
          </div>
        ))}
      </div>
    </>
  );
}

function Plot({ model, selected, change }: { model: ChartModel; selected: string | null; change: WeightChange | undefined }) {
  const hatch = `sc-gap-${useId().replace(/[^A-Za-z0-9_-]/g, '')}`;
  const svgRef = useRef<SVGSVGElement>(null);
  // The hovered sample by its time, not its index: the window slides every second and drops old samples.
  const [hoverAt, setHover] = useState<number | null>(null);
  const shown = hoverAt !== null && model.samples.length > 0 ? sampleIndexAt(model.samples, hoverAt) : null;

  const onMove = (e: PointerEvent<HTMLDivElement>) => {
    const rect = svgRef.current?.getBoundingClientRect();
    if (!rect || rect.width === 0 || model.samples.length === 0) return;
    const vx = ((e.clientX - rect.left) / rect.width) * VIEW.width;
    if (vx < VIEW.x0 || vx > VIEW.x1) {
      setHover(null);
      return;
    }
    const at = model.start + ((vx - VIEW.x0) / (VIEW.x1 - VIEW.x0)) * (model.end - model.start);
    setHover(model.samples[sampleIndexAt(model.samples, at)]?.at ?? null);
  };
  const onKey = (e: KeyboardEvent<HTMLDivElement>) => {
    const last = model.samples.length - 1;
    if (last < 0) return;
    if (e.key === 'ArrowLeft' || e.key === 'ArrowRight') {
      e.preventDefault();
      const step = e.shiftKey ? 12 : 1;
      const from = shown ?? last;
      const next = Math.min(last, Math.max(0, from + (e.key === 'ArrowLeft' ? -step : step)));
      setHover(model.samples[next]?.at ?? null);
    } else if (e.key === 'Escape') {
      setHover(null);
    }
  };

  const changeX = change && change.at >= model.start ? xOf(model, change.at) : null;
  const changeIndex = change ? sampleIndexAt(model.samples, change.at) : -1;
  const changeFair = selected && changeIndex >= 0 ? (model.fairBySample[changeIndex]?.get(selected) ?? 0) : 0;
  const labelled = model.bands.filter((b) => b.last > 0 || b.selected);

  return (
    <div
      className="sc-plot"
      tabIndex={0}
      aria-label="Chart: use the arrow keys to read the samples"
      onPointerMove={onMove}
      onPointerLeave={() => {
        setHover(null);
      }}
      onKeyDown={onKey}
      onBlur={() => {
        setHover(null);
      }}
    >
      <svg
        ref={svgRef}
        viewBox={`0 0 ${VIEW.width} ${VIEW.height}`}
        role="img"
        aria-label={`Running tasks per tenant, stacked${selected ? `, ${selected} on the axis with its fair share as a dashed line` : ''}`}
        data-testid="fairness-chart"
      >
        <defs>
          <pattern id={hatch} width="6" height="6" patternUnits="userSpaceOnUse" patternTransform="rotate(45)">
            <rect width="6" height="6" fill="var(--fy-sunken)" />
            <path d="M0 0v6" stroke="var(--fy-line-strong)" strokeWidth="2" />
          </pattern>
        </defs>
        {model.yTicks.map((t) => (
          <g key={t.value}>
            <line x1={VIEW.x0} x2={VIEW.x1} y1={t.y} y2={t.y} stroke="var(--fy-line)" strokeWidth="1" />
            <text x={VIEW.x0 - 10} y={t.y + 4} textAnchor="end" className="ax">
              {formatSlots(t.value)}
            </text>
          </g>
        ))}
        {model.xTicks.map((t) => (
          <g key={t.at}>
            <line x1={t.x} x2={t.x} y1={VIEW.y0} y2={VIEW.y0 + 5} stroke="var(--fy-line-strong)" />
            <text x={t.x} y={VIEW.y0 + 22} textAnchor="middle" className="ax">
              {t.label}
            </text>
          </g>
        ))}
        {model.bands.map((band) =>
          band.paths.map((d, i) => (
            <path key={`${band.key}-${String(i)}`} d={d} fill={band.color} stroke="var(--fy-surface)" strokeWidth="1.5" strokeLinejoin="round" data-band={band.label} />
          )),
        )}
        {model.gaps.map((g) => (
          <rect key={g.x} x={g.x} y={VIEW.top} width={g.width} height={VIEW.y0 - VIEW.top} fill={`url(#${hatch})`}>
            <title>No samples</title>
          </rect>
        ))}
        {model.fair.map((d, i) => (
          <g key={`fair-${String(i)}`} data-testid="fair-line">
            <path d={d} fill="none" stroke="var(--fy-surface)" strokeWidth="5" strokeLinejoin="round" />
            <path d={d} fill="none" stroke="var(--fy-ink)" strokeWidth="2" strokeDasharray="6 4" strokeLinejoin="round" />
          </g>
        ))}
        {change && changeX !== null && (
          <g>
            <text x={Math.min(Math.max(changeX, VIEW.x0 + 120), VIEW.x1 - 120)} y={22} textAnchor="middle" className="an">
              <tspan className="anb">{hhmm(change.at)}</tspan> {change.tenant} weight {change.from} → {change.to}
            </text>
            <line x1={changeX} x2={changeX} y1={30} y2={VIEW.y0} stroke="var(--fy-ink)" strokeWidth="1" />
            <circle cx={changeX} cy={yOf(model, changeFair)} r="4" fill="var(--fy-ink)" stroke="var(--fy-surface)" strokeWidth="2" />
          </g>
        )}
        {labelled.map((band) => (
          <g key={band.key}>
            <rect x={VIEW.x1 + 10} y={band.labelY - 5} width="10" height="10" rx="3" fill={band.color} />
            <text x={VIEW.x1 + 26} y={band.labelY + 4.5} className="el">
              <tspan className="eln">{band.label.length > 12 ? `${band.label.slice(0, 11)}…` : band.label}</tspan> {band.last}
            </text>
          </g>
        ))}
      </svg>
      {shown !== null && <Tip model={model} index={shown} selected={selected} />}
    </div>
  );
}

export function FairnessChart({
  samples,
  loading,
  intervalMillis,
  palette,
  selected,
  legend,
  headline,
  change,
  minutes,
  onMinutes,
  onSelect,
  now,
}: {
  samples: readonly Sample[];
  loading: boolean;
  intervalMillis: number;
  palette: Palette;
  selected: string | null;
  legend: TenantRow[];
  headline: string;
  change: WeightChange | undefined;
  minutes: Range;
  onMinutes: (m: Range) => void;
  onSelect: (tenant: string) => void;
  now: number;
}) {
  const model = useMemo(() => buildChart({ samples, palette, selected, minutes, intervalMillis, now }), [samples, palette, selected, minutes, intervalMillis, now]);

  return (
    <section className="card sc-chart" aria-label={`Fairness over the last ${minutes === 60 ? 'hour' : `${String(minutes)} minutes`}`}>
      <div className="sc-chart__head">
        <div>
          <span className="label">Running tasks per tenant, last {minutes} minutes</span>
          <h2 className="disp sc-chart__title" data-testid="chart-headline">
            {headline}
          </h2>
        </div>
        <div className="seg" role="group" aria-label="Time range">
          {RANGES.map((m) => (
            <button
              key={m}
              type="button"
              aria-pressed={minutes === m}
              onClick={() => {
                onMinutes(m);
              }}
            >
              {m} min
            </button>
          ))}
        </div>
      </div>
      <div className="sc-chart__keys">
        <Legend rows={legend} palette={palette} selected={selected} onSelect={onSelect} />
        <div style={{ display: 'flex', flexWrap: 'wrap', gap: '8px 18px' }}>
          {selected && (
            <span className="sc-key">
              <svg width="26" height="8" aria-hidden="true">
                <path d="M1 4H25" stroke="var(--fy-ink)" strokeWidth="2" strokeDasharray="6 4" />
              </svg>
              {selected}&apos;s fair share
            </span>
          )}
          {model.gaps.length > 0 && (
            <span className="sc-key">
              <svg width="16" height="12" aria-hidden="true">
                <rect width="16" height="12" rx="2" fill="var(--fy-sunken)" stroke="var(--fy-line-strong)" />
              </svg>
              no sample
            </span>
          )}
        </div>
      </div>
      {loading ? (
        <div style={{ padding: '8px 24px 24px' }} aria-busy="true">
          <Skeleton width="100%" height={300} radius={12} />
        </div>
      ) : samples.length === 0 ? (
        <p className="sc-filling" style={{ padding: '24px' }}>
          No samples in the last {minutes} minutes yet. The leader samples every {Math.round(intervalMillis / 1000)} s; the chart fills in from the right as they arrive.
        </p>
      ) : (
        <Plot model={model} selected={selected} change={change} />
      )}
      {!loading && model.filling && (
        <p className="sc-filling" data-testid="chart-filling">
          {model.samples.length === 1 ? '1 sample' : `${String(model.samples.length)} samples`} so far. The chart fills in from the right as they arrive; samples from before a database restart are not kept.
        </p>
      )}
      <div className="card-foot">
        <span>
          Stacked running tasks from the samples. The dashed line is the selected tenant&apos;s fair share: the running total split by weight among tenants with
          work, capped by each one&apos;s demand. The selected band sits on the axis; tenants past the five busiest are summed as Other.
        </span>
      </div>
    </section>
  );
}
