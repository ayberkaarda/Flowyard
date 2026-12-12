import { useMemo, useState } from 'react';
import { useSearchParams } from 'react-router';
import { ApiError, NetworkError } from '../api/client';
import { describeError } from '../api/errors';
import { useSchedulingOverview, useSchedulingSamples, useTenantWeights, type Overview, type TenantWeight } from '../api/scheduling';
import { Icon } from '../components/icons';
import { Skeleton, StateDot, Stat } from '../components/ui';
import { clock } from '../domain/format';
import { useNow } from '../hooks/useNow';
import { RANGES, type Range } from '../features/scheduling/chart';
import { FairnessChart } from '../features/scheduling/FairnessChart';
import { NewWeightForm, TenantTable } from '../features/scheduling/TenantTable';
import { OpenRuns, PriorityLanes } from '../features/scheduling/TenantDetail';
import { NAMED_SLOTS, slotOf } from '../features/scheduling/palette';
import { chartHeadline, formatAge, isStale, sampleAge, shareScale, tenantRows, weightChanges, type TenantRow } from '../features/scheduling/view';
import '../features/scheduling/scheduling.css';

function Sampled({ overview, age, stale }: { overview: Overview; age: number | null; stale: boolean }) {
  const every = `every ${String(Math.round(overview.sampleIntervalMillis / 1000))} s by the leader`;
  if (overview.sampledAt === null || age === null) {
    return (
      <div className="sc-sampled" data-testid="sampled">
        <span className="sc-live sc-live--none">
          <i aria-hidden="true" />
          No sample yet
        </span>
        <span className="label stat__label">{every}</span>
      </div>
    );
  }
  return (
    <div className="sc-sampled" data-testid="sampled">
      <span className={`sc-live${stale ? ' sc-live--stale' : ''}`} data-stale={stale}>
        <i aria-hidden="true" />
        Sampled {formatAge(age)} ago
      </span>
      <span className="label stat__label">
        {clock(overview.sampledAt)} · {every}
      </span>
    </div>
  );
}

function LoadingPage() {
  return (
    <section className="card sc-states" aria-busy="true" aria-label="Loading scheduling">
      <div style={{ display: 'flex', gap: 28 }}>
        <Skeleton width={64} height={48} />
        <Skeleton width={48} height={48} />
        <Skeleton width={120} height={48} />
      </div>
      <Skeleton width="100%" height={260} radius={12} />
      <Skeleton width="80%" height={16} />
      <Skeleton width="64%" height={16} />
    </section>
  );
}

function LoadError({ error, onRetry }: { error: unknown; onRetry: () => void }) {
  const missing = error instanceof ApiError && error.status === 404;
  return (
    <section className="card empty" role="alert" aria-label="Scheduling didn't load">
      <StateDot state="dead" size={56} ring={0} glyph={22} />
      <h2 className="disp empty__title">{missing ? "This API doesn't schedule by tenant." : "Scheduling didn't load."}</h2>
      <p>
        {error instanceof NetworkError ? "Couldn't reach the API. It may still be starting." : describeError(error)} Claims on the workers are not affected.
      </p>
      {!missing && (
        <div>
          <button type="button" className="btn" onClick={onRetry}>
            Try again
          </button>
        </div>
      )}
    </section>
  );
}

function Nothing({ overview, weights, onSet }: { overview: Overview; weights: TenantWeight[]; onSet: () => void }) {
  const first = overview.sampledAt === null;
  return (
    <section className="card empty" aria-label="Nothing to share">
      <h2 className="disp empty__title">{first ? 'No sample yet.' : 'Nothing is waiting or running.'}</h2>
      <p>
        {first
          ? `The leader samples every ${String(Math.round(overview.sampleIntervalMillis / 1000))} s; this page fills in at the first sample.`
          : 'Tenants show up here when they have tasks ready or running.'}{' '}
        Every run gets a tenant: its workflow&apos;s name unless the definition, trigger or start request names another.
      </p>
      {weights.length > 0 && (
        <p className="faint" style={{ fontSize: 13 }}>
          Weights you set stay:{' '}
          {weights.map((w, i) => (
            <span key={w.tenant}>
              {i > 0 && ', '}
              <b className="muted">{w.tenant}</b> {w.weight}
            </span>
          ))}
          .
        </p>
      )}
      <div>
        <button type="button" className="btn" onClick={onSet}>
          Set a weight
        </button>
      </div>
    </section>
  );
}

/** Legend order: the named tenants in colour order, then the selected one if it has no colour. */
function legendRows(rows: TenantRow[], palette: Overview['palette'], selected: string | null): TenantRow[] {
  const named = rows
    .filter((r) => slotOf(palette, r.tenant))
    .sort((a, b) => NAMED_SLOTS.indexOf(slotOf(palette, a.tenant) ?? 't5') - NAMED_SLOTS.indexOf(slotOf(palette, b.tenant) ?? 't5'));
  const sel = rows.find((r) => r.tenant === selected);
  return sel && !named.includes(sel) ? [...named, sel] : named;
}

export function SchedulingPage() {
  const [params, setParams] = useSearchParams();
  const minutes: Range = params.get('range') === String(RANGES[0]) ? RANGES[0] : RANGES[1];
  const setMinutes = (m: Range) => {
    setParams(
      (prev) => {
        const next = new URLSearchParams(prev);
        if (m === RANGES[1]) next.delete('range');
        else next.set('range', String(m));
        return next;
      },
      { replace: true },
    );
  };
  const [adding, setAdding] = useState(false);
  const overview = useSchedulingOverview({ poll: true });
  const samples = useSchedulingSamples(minutes);
  const weights = useTenantWeights();
  const now = useNow(1000);

  const data = overview.data;
  const rows = useMemo(() => tenantRows(data, weights.data), [data, weights.data]);
  const changes = useMemo(() => weightChanges(samples.data?.samples ?? []), [samples.data]);
  const requested = params.get('tenant') || null;
  const busiest = rows.find((r) => !r.idle)?.tenant ?? null;
  const selected = requested ?? busiest;
  const selectedRow = rows.find((r) => r.tenant === selected);

  const select = (tenant: string) => {
    setParams(
      (prev) => {
        const next = new URLSearchParams(prev);
        next.set('tenant', tenant);
        return next;
      },
      { replace: true },
    );
  };

  const age = data ? sampleAge(data, overview.dataUpdatedAt, now) : null;
  // The chart's right edge on the server's clock: sampledAt + age is the server's time when the overview was read.
  const skew = data?.sampledAt && data.sampleAgeMillis !== null ? Date.parse(data.sampledAt) + data.sampleAgeMillis - overview.dataUpdatedAt : 0;
  const serverNow = now + (Number.isFinite(skew) ? skew : 0);
  const stale = data ? isStale(age, data.sampleIntervalMillis) : false;
  const withWork = rows.filter((r) => !r.idle);
  const waiting = withWork.filter((r) => r.waiting).length;

  let body;
  if (overview.isPending) {
    body = <LoadingPage />;
  } else if (!data) {
    body = <LoadError error={overview.error} onRetry={() => void overview.refetch()} />;
  } else if (withWork.length === 0) {
    body = (
      <>
        {adding && (
          <section className="card" style={{ overflow: 'hidden' }}>
            <NewWeightForm
              known={new Set()}
              onClose={() => {
                setAdding(false);
              }}
            />
          </section>
        )}
        <Nothing
          overview={data}
          weights={weights.data ?? []}
          onSet={() => {
            setAdding(true);
          }}
        />
      </>
    );
  } else {
    body = (
      <>
        <FairnessChart
          samples={samples.data?.samples ?? []}
          loading={samples.isPending}
          intervalMillis={samples.data?.sampleIntervalMillis ?? data.sampleIntervalMillis}
          palette={data.palette}
          selected={selected}
          legend={legendRows(rows, data.palette, selected)}
          headline={chartHeadline(selectedRow, selected ? changes.get(selected) : undefined)}
          change={selected ? changes.get(selected) : undefined}
          minutes={minutes}
          onMinutes={setMinutes}
          onSelect={select}
          now={serverNow}
        />
        {samples.isError && !samples.data && (
          <div className="banner banner--error" role="alert">
            <Icon name="warning" size={16} strokeWidth={1.8} />
            <span>The last {minutes} minutes didn&apos;t load: {describeError(samples.error)}</span>
          </div>
        )}
        <TenantTable
          rows={rows}
          palette={data.palette}
          selected={selected}
          onSelect={select}
          scale={shareScale(data.tenants)}
          sampledAt={data.sampledAt}
          changes={changes}
          adding={adding}
          onAdding={setAdding}
        />
        {selectedRow ? (
          <div className="sc-pair">
            <PriorityLanes row={selectedRow} palette={data.palette} />
            <OpenRuns tenant={selectedRow.tenant} />
          </div>
        ) : (
          selected && (
            <div className="banner sc-banner-info" data-testid="unknown-tenant">
              <Icon name="info" size={16} strokeWidth={1.8} />
              <span>
                <b>{selected}</b> has no work in this sample and no weight of its own: it runs at weight 1 when it has work.
              </span>
            </div>
          )
        )}
      </>
    );
  }

  return (
    <>
      <div className="phead">
        <div className="phead__title">
          <h1 className="disp h-l">Scheduling</h1>
          <p>Free slots go to the tenant with the lowest share for its weight. Priority orders work inside a tenant only.</p>
        </div>
        {data && (
          <div className="stats">
            <Stat value={data.runningTotal} label="tasks running" testId="stat-running-total" />
            <Stat value={withWork.length} label={withWork.length === 1 ? 'tenant with work' : 'tenants with work'} testId="stat-tenants" />
            <div className="stat" data-testid="stat-waiting">
              <div className="stat__num disp">
                <span className={waiting > 0 ? 'stat__accent--warn' : undefined}>{waiting}</span>
              </div>
              <span className="label stat__label">waiting below its share</span>
            </div>
            <Sampled overview={data} age={age} stale={stale} />
          </div>
        )}
      </div>

      {/* While polls fail the age grows from the last answer: that is the API, not the leader (the error banner says so). */}
      {data && stale && !overview.isError && (
        <div className="banner banner--warn" role="status" data-testid="stale-banner">
          <Icon name="warning" size={16} strokeWidth={1.8} />
          <span>No leader is sampling right now. Workers keep claiming fairly; only this view is behind. It catches up at the next leader&apos;s first sample.</span>
        </div>
      )}
      {data && overview.isError && (
        <div className="banner banner--error" role="alert" data-testid="poll-error">
          <Icon name="warning" size={16} strokeWidth={1.8} />
          <span>
            {describeError(overview.error)} Showing the sample from {clock(data.sampledAt)}; the page keeps trying.
          </span>
        </div>
      )}

      {body}
    </>
  );
}
