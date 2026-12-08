# ADR 0001: PostgreSQL SKIP LOCKED as the task queue

Status: Accepted

## Context

Workers must claim ready tasks without two workers ever receiving the same task. Task state, dependencies and run history already live in PostgreSQL, and a task becomes ready as part of a transaction that also updates its parents. We want the queue to be durable and to share transactions with that state, while keeping the number of moving parts low.

## Decision

We use PostgreSQL itself as the queue. A worker claims work with a single statement that selects a ready task with `FOR UPDATE SKIP LOCKED`, `LIMIT 1`, and updates it to `RUNNING` with a lease in the same statement. A partial index on `(state, available_at)` where `state = 'READY'` keeps the claim query cheap. Rows locked by another claimer are skipped rather than waited on, so concurrent workers spread across distinct tasks.

## Consequences

- Enqueue, state transitions and child promotion happen in one transaction. There is no dual-write problem between a database and a broker.
- Operations stay simple: one stateful dependency, one backup story, one place to inspect the queue with plain SQL.
- Throughput is bounded by what a single PostgreSQL instance can sustain. That is enough for our target, and we will measure it in a benchmark.
- Polling adds some claim latency and constant light load. We accept this and can tune the poll interval.
- Delivery is at-least-once. Handlers must be idempotent, and we pass an idempotency key to them.
- Long-running transactions and table bloat from frequent updates need attention (autovacuum settings, short claim transactions).

## Alternatives considered

- Redis streams: fast and with consumer groups, but it adds a second system whose state must stay consistent with PostgreSQL. Atomically moving a task and updating its dependents across both stores is not possible without extra protocols, and a Redis failure would need its own recovery path.
- RabbitMQ: a mature broker with acknowledgements and dead-lettering, but it also splits state across two systems and adds operational weight. DAG dependency tracking would still live in PostgreSQL, so the broker would only duplicate part of the queue.
