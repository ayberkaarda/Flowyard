import { useQuery } from '@tanstack/react-query';

export type ApiHealth = 'UP' | 'DOWN' | 'UNREACHABLE';

export const HEALTH_PATH = '/api/actuator/health';
export const HEALTH_POLL_MS = 5_000;

/**
 * Maps a Spring Boot actuator response onto three operator-facing outcomes.
 * Actuator answers 503 with `{"status":"DOWN"}` when a component is unhealthy,
 * so a non-2xx response with a parseable body still means the API is reachable.
 */
export function classifyHealth(httpStatus: number, body: unknown): ApiHealth {
  const status = typeof body === 'object' && body !== null && 'status' in body ? body.status : undefined;
  if (typeof status === 'string') {
    return status.toUpperCase() === 'UP' && httpStatus < 400 ? 'UP' : 'DOWN';
  }
  // No actuator body: a proxy answered on behalf of a backend that is not there.
  return 'UNREACHABLE';
}

export async function fetchHealth(signal?: AbortSignal): Promise<ApiHealth> {
  let response: Response;
  try {
    response = await fetch(HEALTH_PATH, { signal, headers: { Accept: 'application/json' } });
  } catch (error) {
    if (signal?.aborted) throw error;
    return 'UNREACHABLE';
  }
  const body: unknown = await response.json().catch(() => null);
  return classifyHealth(response.status, body);
}

export function useApiHealth() {
  return useQuery({
    queryKey: ['api-health'],
    queryFn: ({ signal }) => fetchHealth(signal),
    refetchInterval: HEALTH_POLL_MS,
    refetchIntervalInBackground: false,
    retry: false,
    staleTime: 0,
  });
}
