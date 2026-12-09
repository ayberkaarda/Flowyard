import { expect, type APIRequestContext } from '@playwright/test';
import { API_TOKEN } from './signIn';

export const auth = { Authorization: `Bearer ${API_TOKEN}` };

export interface Cluster {
  servedBy: string;
  leaderInstanceId: string | null;
  term: { epoch: number; instanceId: string; since: string } | null;
  instances: { instanceId: string; role: string; connectedAt: string | null }[];
}

/** GET /cluster through the dashboard's proxy, as the operator. */
export async function readCluster(request: APIRequestContext): Promise<Cluster> {
  const answer = await request.get('/api/cluster', { headers: auth });
  expect(answer.status()).toBe(200);
  return (await answer.json()) as Cluster;
}
