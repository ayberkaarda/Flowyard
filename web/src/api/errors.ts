import { ApiError, NetworkError } from './client';

export function describeError(error: unknown): string {
  if (error instanceof NetworkError) return "Couldn't reach the API. It may still be starting.";
  if (error instanceof ApiError) return error.problem?.detail ?? error.problem?.title ?? `The API answered ${error.status}.`;
  return error instanceof Error ? error.message : 'Something went wrong.';
}
