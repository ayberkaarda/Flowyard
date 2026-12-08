import type { ApiHealth } from '../api/health';
import { HEALTH_POLL_MS, useApiHealth } from '../api/health';

const COPY: Record<ApiHealth | 'CHECKING', { label: string; tone: string }> = {
  CHECKING: { label: 'Checking API', tone: 'unknown' },
  UP: { label: 'API online', tone: 'up' },
  DOWN: { label: 'API degraded', tone: 'down' },
  UNREACHABLE: { label: 'API unreachable', tone: 'down' },
};

function formatTime(epochMs: number): string {
  return new Date(epochMs).toLocaleTimeString(undefined, {
    hour: '2-digit',
    minute: '2-digit',
    second: '2-digit',
    hour12: false,
  });
}

export function ApiStatus() {
  const { data, dataUpdatedAt, isFetching } = useApiHealth();
  const key = data ?? 'CHECKING';
  const copy = COPY[key];
  const checkedAt = dataUpdatedAt > 0 ? formatTime(dataUpdatedAt) : null;

  return (
    <div
      className="api-status"
      data-tone={copy.tone}
      role="status"
      aria-live="polite"
      title={`Polls /api/actuator/health every ${HEALTH_POLL_MS / 1000}s`}
    >
      <span className="api-status__dot" data-fetching={isFetching || undefined} aria-hidden="true" />
      <div className="api-status__text">
        <span className="api-status__label">{copy.label}</span>
        <span className="api-status__detail">
          {checkedAt ? `Checked ${checkedAt}` : 'Contacting control plane'}
        </span>
      </div>
    </div>
  );
}
