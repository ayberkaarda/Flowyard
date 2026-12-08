import type { DagGraph } from './types';

/**
 * A static ETL-shaped run used to preview the state palette before the API exists.
 * Every task state appears at least once, in a position that is legal for the engine.
 */
export const DEMO_DAG: DagGraph = {
  tasks: [
    { key: 'extract.orders', handler: 'http.call', state: 'SUCCEEDED', attempt: 1, maxAttempts: 3 },
    { key: 'extract.customers', handler: 'http.call', state: 'SUCCEEDED', attempt: 1, maxAttempts: 3 },
    { key: 'extract.events', handler: 'http.call', state: 'FAILED_RETRYABLE', attempt: 2, maxAttempts: 5 },
    { key: 'extract.inventory', handler: 'fail.randomly', state: 'DEAD', attempt: 3, maxAttempts: 3 },
    { key: 'clean.orders', handler: 'sql.transform', state: 'SUCCEEDED', attempt: 1, maxAttempts: 3 },
    { key: 'join.customers', handler: 'sql.transform', state: 'RUNNING', attempt: 1, maxAttempts: 3 },
    { key: 'enrich.geo', handler: 'http.call', state: 'READY', attempt: 0, maxAttempts: 3 },
    { key: 'sessionize.events', handler: 'sql.transform', state: 'PENDING', attempt: 0, maxAttempts: 3 },
    { key: 'reconcile.stock', handler: 'sql.transform', state: 'UPSTREAM_FAILED', attempt: 0, maxAttempts: 3 },
    { key: 'publish.report', handler: 'report.render', state: 'PENDING', attempt: 0, maxAttempts: 3 },
    { key: 'backfill.legacy', handler: 'sql.transform', state: 'CANCELLED', attempt: 1, maxAttempts: 3 },
  ],
  edges: [
    { parent: 'extract.orders', child: 'clean.orders' },
    { parent: 'clean.orders', child: 'join.customers' },
    { parent: 'extract.customers', child: 'join.customers' },
    { parent: 'clean.orders', child: 'enrich.geo' },
    { parent: 'extract.events', child: 'sessionize.events' },
    { parent: 'extract.inventory', child: 'reconcile.stock' },
    { parent: 'join.customers', child: 'publish.report' },
    { parent: 'enrich.geo', child: 'publish.report' },
    { parent: 'sessionize.events', child: 'publish.report' },
    { parent: 'reconcile.stock', child: 'publish.report' },
  ],
};
