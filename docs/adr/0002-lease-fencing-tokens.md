# ADR 0002: Leases, heartbeats and fencing tokens

Status: Accepted

## Context

Workers can crash, hang or be partitioned from the database while holding a task. We must reclaim such tasks so the workflow finishes. A worker that was only slow may wake up after its task was given to someone else, and its late writes must not corrupt the new attempt.

## Decision

Claiming a task grants a lease: `lease_until` is set to now plus a lease duration (30 seconds by default) and a fresh `lease_token` (a UUID) is stored on the row. The worker sends a heartbeat at a shorter interval (10 seconds by default) that extends `lease_until`. A lease reaper periodically finds `RUNNING` tasks whose `lease_until` is in the past, increments the attempt, applies backoff, and sets them back to `READY`, or moves them to the dead-letter queue when attempts are exhausted.

Every worker write (heartbeat, completion, failure, log append for state changes) includes `WHERE id = ? AND lease_token = ?`. Each new claim issues a new token, so writes from a previous holder match zero rows and are rejected. The worker treats a zero-row result as loss of the lease and stops work on that task.

## Consequences

- Crashed workers are detected within the lease duration plus the reaper interval, with no coordination service.
- Zombie workers cannot overwrite the outcome of a later attempt.
- A task can still run more than once, since a slow worker may do side effects before it learns it lost the lease. Handlers must be idempotent, and we pass idempotency keys.
- Lease duration trades detection time against false reclaims under pauses such as garbage collection. We make both values configurable.
- Clock skew matters little because the database clock (`now()`) is the only clock used for lease decisions.

## Alternatives considered

- Failure detection by connection loss only (for example advisory locks held per session): simple, but a hung worker with a live connection is never reclaimed, and it ties task ownership to connection lifetime.
- Leases without fencing: reclaim works, but a delayed worker could complete a task that another worker is now running, which breaks correctness.
- External coordination (ZooKeeper, etcd, Redis locks): adds a dependency and does not remove the need for fencing at the write.
