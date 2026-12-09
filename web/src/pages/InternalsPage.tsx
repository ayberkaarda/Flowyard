import { ApiError } from '../api/client';
import { useClaimPlan } from '../api/internals';
import { ErrorCard } from '../components/ErrorCard';
import { Icon } from '../components/icons';
import { Skeleton, Stat } from '../components/ui';
import { ControlPlaneCard } from '../features/cluster/ControlPlaneCard';
import { ClaimPlanView } from '../features/internals/ClaimPlanView';

function Millis({ value }: { value: number | null }) {
  if (value === null) return <>—</>;
  const text = value < 1 ? value.toFixed(2) : value < 10 ? value.toFixed(1) : String(Math.round(value));
  return (
    <>
      {text}
      <span className="stat__unit"> ms</span>
    </>
  );
}

function LoadingPlan() {
  return (
    <div aria-busy="true" style={{ display: 'flex', flexDirection: 'column', gap: 24 }}>
      <div className="stage verdict">
        <Skeleton width={260} height={88} radius={12} />
        <div style={{ display: 'flex', flexDirection: 'column', gap: 12, flex: 1 }}>
          <Skeleton width={280} height={28} radius={999} />
          <Skeleton width="min(560px, 90%)" height={16} />
          <Skeleton width="min(420px, 70%)" height={16} />
        </div>
      </div>
      <div className="card card--pad" style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
        {[0, 1, 2].map((i) => (
          <Skeleton key={i} width={`calc(100% - ${i * 28}px)`} height={44} style={{ marginLeft: i * 28 }} />
        ))}
      </div>
      <span className="muted" style={{ fontSize: 13 }}>
        Running EXPLAIN ANALYZE on the claim…
      </span>
    </div>
  );
}

export function InternalsPage() {
  const plan = useClaimPlan();
  const data = plan.data;
  const missing = plan.error instanceof ApiError && plan.error.status === 404;

  return (
    <>
      <div className="phead internals-head">
        <div className="phead__title">
          <span className="eyebrow">Internals · the claim query</span>
          <h1 className="disp h-l">Is the claim using the index?</h1>
          <p>
            Every worker takes work with one query that skips rows other workers hold. This runs its row selection under EXPLAIN
            ANALYZE, so you can see which path Postgres takes and what it costs.
          </p>
        </div>
        <div className="stats">
          <Stat value={data?.readyCount != null ? data.readyCount.toLocaleString('en-US') : '—'} label="tasks ready now" testId="stat-ready" />
          <Stat value={<Millis value={data?.executionMs ?? null} />} label="to find the next task" />
        </div>
      </div>

      {plan.isPending ? (
        <LoadingPlan />
      ) : plan.isError || !data ? (
        <ErrorCard
          title={missing ? "This API doesn't show its internals." : "The plan didn't load."}
          error={plan.error}
          onRetry={missing ? undefined : () => void plan.refetch()}
        />
      ) : (
        <ClaimPlanView
          plan={data}
          refresh={
            <button
              type="button"
              className="btn"
              onClick={() => {
                void plan.refetch();
              }}
              disabled={plan.isFetching}
              aria-busy={plan.isFetching}
            >
              <Icon name="refresh" />
              {plan.isFetching ? 'Refreshing…' : 'Refresh'}
            </button>
          }
        />
      )}

      <ControlPlaneCard />
    </>
  );
}
