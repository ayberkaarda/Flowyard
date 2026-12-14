import { ApiError } from './client';
import { LateAnswerError } from './timeLimit';

/** True when asking again cannot help: the API refused the request itself. */
export const isRefusal = (error: unknown): boolean => error instanceof ApiError && error.status < 500;

/** Two quick retries. A read that ran into its time limit is not retried: the page has waited long enough. */
export const retryRead = (failures: number, error: unknown): boolean => !isRefusal(error) && !(error instanceof LateAnswerError) && failures < 2;
