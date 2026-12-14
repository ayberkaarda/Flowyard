# Polyglot worker

Flowyard's workers can be written in any language that speaks HTTP and JSON. The API serves a small **worker API**
on its own port, and `worker-go/` is a worker written in Go that uses it. The Java worker keeps its direct database
connection; both kinds share one queue, one fair order, the same leases, retries and dead-letter queue, and can run
side by side. The decisions behind this are in [ADR 0012](adr/0012-polyglot-worker.md).

- [What the worker API is and is not](#what-the-worker-api-is-and-is-not)
- [Running the Go worker](#running-the-go-worker)
- [Credentials](#credentials)
- [Network placement and TLS](#network-placement-and-tls)
- [Mixed fleets and the handler set](#mixed-fleets-and-the-handler-set)
- [The protocol](#the-protocol)
- [Writing a worker in another language](#writing-a-worker-in-another-language)
- [Conformance](#conformance)
- [Handlers of the Go worker](#handlers-of-the-go-worker)
- [Settings](#settings)
- [What is not there yet](#what-is-not-there-yet)

## What the worker API is and is not

A remote worker registers a **session**, **claims** tasks, renews their **leases** with heartbeats, and reports each
attempt's outcome. The API runs the Java worker's own claim and outcome code for it: the claim is the same weighted
fair claim (ADR 0010), a success is recorded by the same transaction (ADR 0004 and 0006), a failure goes through the
same retry policy. The server decides everything that protects state: the lease length, the heartbeat interval, the
attempt timeout, retries, the release bound, output checks, the task log budget. A remote worker can only act on the
tasks it holds a lease on, and only through these calls.

A remote worker holds no database credentials. Compared with a Java worker, which can change any row, a leaked
worker credential exposes only the tasks it can claim (their inputs and run params) and the outcomes of the tasks it
holds.

The worker API is **off by default**. The contract is the OpenAPI document
[`schema/worker-api.openapi.json`](../schema/worker-api.openapi.json).

## Running the Go worker

With Docker Compose, the `polyglot` profile adds a `worker-go` service and `scripts/polyglot.sh` turns the worker API
on and narrows the handler set:

```sh
bash scripts/polyglot.sh                     # Java and Go workers side by side
bash scripts/polyglot.sh --scale worker=0    # Go workers only
docker compose --profile polyglot down       # stop
```

It is the same as:

```sh
FLOWYARD_WORKER_API_ENABLED=true FLOWYARD_HANDLERS_KNOWN=echo,sleep,fail.randomly,collect \
  docker compose --profile polyglot up -d --build --wait
```

Start a run of `examples/fanout-wide-200.json` and open it in the dashboard: tasks that ran on a Go worker have a
worker id with a colon (`compose:<container>`).

The image is built from `worker-go/Dockerfile` (a static binary on a distroless base, user 65532). It has no shell;
its health check is `flowyard-worker health`, which reads the worker's `/healthz`.

To run the binary yourself: `cd worker-go && go build -o flowyard-worker ./cmd/flowyard-worker`, then set the
[settings](#settings) and start it. It stops on `SIGTERM`: no new claims, in-flight tasks may finish within the
grace period, the rest are handed back, the session ends. A second signal exits at once.

A task's log lines are sent every second, every 50 lines and with the outcome, beside the running handler. A batch whose
reply is lost or that the API cannot take right now is repeated with its number for up to 5 s, but not past the time at
which the worker gives the task up or the attempt's deadline; then the worker drops it and logs "dropped task log
lines". When the handler has ended, its last lines hold up the outcome for at most 1 s. Up to 10,000 lines of a task wait
to be sent, later ones are dropped. Against an API without `log-seq` a batch is sent once.

A worker with free slots and nothing to claim polls with a growing delay (`pollMillis` to `maxPollMillis`). When one of
its own successes made tasks claimable it claims at once, so the steps of a chain normally follow each other without
that delay.

## Credentials

Workers authenticate with **worker credentials**, never with the operator token: `Authorization: Bearer
fyw_<name>_<secret>`. Only a SHA-256 digest of the secret is stored. The operator manages them on the operator port:

```sh
# Create: the token is shown once.
curl -s -X POST -H "Authorization: Bearer $FLOWYARD_API_TOKEN" -H 'Content-Type: application/json' \
  -d '{"name":"workers-2027-01","maxLeases":256}' http://localhost:8080/worker-credentials
# List (never a secret), with live sessions and leases.
curl -s -H "Authorization: Bearer $FLOWYARD_API_TOKEN" http://localhost:8080/worker-credentials
# Revoke.
curl -s -X POST -H "Authorization: Bearer $FLOWYARD_API_TOKEN" \
  http://localhost:8080/worker-credentials/workers-2026-12/revoke
```

- **Rotation** is by overlap: create a new credential, move the workers to it, revoke the old one. There is no update.
- **Revocation** reaches every API replica within 5 s (each holds the credentials in memory and reloads them).
  `expiresAt` is checked on every request. The tasks a revoked credential's workers hold are not released by the API
  (a handler may still be running): their leases expire and the reaper reclaims them, spending the attempt. Drain the
  workers before revoking when that matters.
- **Limits that follow the work:** a credential holds at most `maxLeases` live leases (set at creation, default 256)
  and a session at most its `concurrency`. Calls that claim tasks or record an outcome have no rate limit. Every other
  call (empty claims, claims with `reconcile`, heartbeats, log and fan-in calls, releases, repeats, refused outcomes)
  counts against a rate per credential and replica: 200 per second plus one per lease of `maxLeases`, burst twice that,
  then `429`. A very large `maxLeases` therefore also lifts the rate.
- **What no limit prevents:** a credential may claim and fail (or complete with a useless output) as fast as the
  database allows, which can send a whole queue to the dead-letter queue. Treat a worker credential as able to spoil
  every queued task; revoke it and requeue the dead letters if it leaks.
- **Task logs:** 10,000 lines per attempt, and 1,000 lines per second per credential and replica (burst twice that),
  which the first 10 lines of each attempt do not count against.
  Lines are best effort: their commit does not wait for PostgreSQL's WAL flush, so a crash of the database server can
  lose the last lines (under a second of them). Claims, outcomes and releases always wait for it, and a durable outcome
  makes the lines written before it durable too. The line "attempt N succeeded" is part of the success itself.
- **Per replica, shared by all credentials:** at most 4 requests with a body over 64 KiB, and separately at most 4
  fan-in reads, at once (`429` beyond; one busy credential can take every permit, others then retry); 512 connections
  on the worker port; failed authentications beyond 200 per second are answered after a delay (never a valid token).
- **`maxLeases` and throughput:** size it to at least the sum of the concurrencies of the workers that share the
  credential (the default fits 32 workers of 8 slots). Up to that sum the workers claim in parallel. Beyond it the
  credential's claims run one at a time across all replicas, because its leases must be counted: still correct, but
  slower for very short tasks. `flowyard_worker_api_claim_transaction_seconds{mode="serialised"}` shows it happening.
- **Bootstrap:** `FLOWYARD_WORKER_API_BOOTSTRAP_TOKEN` (a full token) is inserted at startup when its name is free;
  it never replaces a stored digest or clears a revocation. The compose default (`compose`) is public knowledge:
  revoke it, or set another value, before the worker port is reachable by anyone else.

## Network placement and TLS

The worker API listens on its own connector: `flowyard.worker-api.port` (default 8082) on
`flowyard.worker-api.address` (default `127.0.0.1`). The operator routes do not exist on that port, and the worker
routes do not exist on the operator port. Worker authentication is enforced even when the operator API runs with
`allow-anonymous`.

The API speaks plain HTTP. **TLS is mandatory as soon as the worker port is reachable from outside the host or a
private network**: put a TLS reverse proxy in front of it, as for the operator port. The Go worker refuses a plain
`http://` URL to anything but a loopback address unless `FLOWYARD_WORKER_API_INSECURE=true` is set (compose sets it on
its private network), requires TLS 1.2 or later, never follows a redirect and never sends its credential to another
origin. Mutual TLS, if wanted, belongs to the proxy. Proxies need no special timeouts: every call returns at once.

The worker API has its own database pool (`flowyard.worker-api.db-pool-size`, default 8, 2 s to get a connection, then
`503`), so remote workers cannot starve the operator API, the event stream or the leader's loops. Each replica uses 8
more connections with the worker API on. Credentials are reloaded through the main pool, so a saturated worker pool
does not hold off a revocation. With several API replicas, workers may use any of them: no call needs the
leader.

## Mixed fleets and the handler set

Every claiming worker must be able to run every handler the API accepts; otherwise a worker would claim tasks it
cannot run and spend their attempts. A remote worker proves it when it registers (`409 HANDLERS_MISSING` names what it
lacks). The Go worker runs `echo`, `sleep`, `fail.randomly` and `collect`, not `http.call`, so the polyglot profile sets
`FLOWYARD_HANDLERS_KNOWN=echo,sleep,fail.randomly,collect` on the API: definitions with `http.call` are then refused.

Definitions stored before the set was narrowed are refused when a run is created (`409 HANDLER_UNAVAILABLE`, also for
re-runs and trigger firings, which record a failed firing), and the API logs one warning at startup listing them.

A task may move between kinds: attempt 1 on a Java worker, attempt 2 on a Go worker after a crash. That is the same as
moving between two Java workers. Worker ids of remote workers are `<credential>:<instance>`; Java worker ids may not
contain a colon.

## The protocol

All calls are `POST` under `/worker/v1`, with the credential and (after registration) `Flowyard-Session: <id>`.
Task-level results are `200` with a `result`; errors are `application/problem+json` with a `code`. There are no
wall-clock times: every duration is milliseconds measured on the server just before it answers.

| Call | Body | Answer |
|---|---|---|
| `/sessions` | `protocol`, `instance`, `incarnation`, `kind`, `version`, `handlers`, `concurrency` | `sessionId`, `workerId`, `leaseMillis`, `heartbeatMillis`, `pollMillis`, `maxPollMillis`, limits, `features` |
| `/sessions/end` | (empty) | `204` |
| `/claims` | `max`, `reconcile`, `held` | `tasks` (each with `leaseToken`, `leaseRemainingMillis`, `timeoutRemainingMillis`, `input`, `params`, `hasFanIn`, ...), `claimMillis` |
| `/heartbeats` | `leases`: `taskId`, `leaseToken` | per lease `renewed` (`leaseRemainingMillis`), `timeout`, `cancelled` or `lost` |
| `/tasks/{id}/fan-in` | `leaseToken` | `fanIn` of a running join |
| `/tasks/{id}/logs` | `leaseToken`, `attempt`, `seq`, `lines` | `written` (`replayed`), `budget_exhausted`, `cancelled` or `lease_lost` |
| `/tasks/{id}/complete` | `leaseToken`, `attempt`, `output`, `logs` | `succeeded` (`readied`), `retry_scheduled`, `dead`, `released`, `cancelled`, `lease_lost`; `replayed` |
| `/tasks/{id}/fail` | `leaseToken`, `attempt`, `kind` (`handler_error`, `timeout`), `error`, `logs` | `retry_scheduled`, `dead`, `cancelled`, `lease_lost`; `replayed` |
| `/tasks/{id}/release` | `leaseToken`, `attempt`, `reason` (`shutdown`, `stale_claim`, `fan_in_unavailable`) | `released`, or a counted failure after the third release |

**Repeating a call.** Every call can time out with its effect unknown, and every replica recognises the repeat:

- `complete` and `fail` answer what the first call recorded, with `replayed: true`: `succeeded` when the output is the
  same (`409 OUTCOME_CONFLICT` when it is not), `retry_scheduled` or `dead` for a failed attempt, also one the server
  recorded itself because the attempt ran out of time. The first recorded failure stands, whatever kind and error the
  repeat names; `retryInMillis` is what is left of the delay. The log lines of the call are stored once.
- `logs` with a `seq` is written once: the number must be higher than the last one stored for the lease, else the
  answer is `written` with `replayed: true` and `written: 0`. Gaps are fine. A repeat must carry the same number and the
  same lines. Without `seq` every call writes, so such a batch must not be repeated after an unclear failure.
- The server offers `seq` with the feature `log-seq` in the answer to the registration. While replicas are being
  upgraded the next call can still reach an older one, which answers `400 INVALID_REQUEST` and writes nothing: send the
  batch again without `seq`, and stop numbering until the next registration.
- The answer to a failed attempt is kept for ten minutes, or twice the lease when that is longer. After that, and for a
  lease that ended in another way (the reaper, a `release`, a reconciling claim), the answer is `lease_lost`.

A walk-through with `curl` (the compose bootstrap credential, the worker port reached from inside the compose network
or with the port published for a test):

```sh
W="Authorization: Bearer fyw_compose_flowyard-local-dev-worker-token-change-me"
S=$(curl -s -H "$W" -H 'Content-Type: application/json' http://localhost:8082/worker/v1/sessions \
  -d "{\"protocol\":1,\"instance\":\"curl\",\"incarnation\":\"$(uuidgen | tr A-Z a-z)\",\"kind\":\"curl\",
       \"handlers\":[\"echo\",\"sleep\",\"fail.randomly\",\"collect\"],\"concurrency\":1}" | jq -r .sessionId)
curl -s -H "$W" -H "Flowyard-Session: $S" -H 'Content-Type: application/json' \
  http://localhost:8082/worker/v1/claims -d '{"max":1}'
# then .../tasks/<taskId>/complete with {"leaseToken":"...","attempt":1,"output":{...}}
```

## Writing a worker in another language

What a worker must do, in the order it matters:

1. **Register once per process**, with a fresh random `incarnation`. Use the timings the session answers; a worker has
   no lease setting of its own. On `WORKER_ID_IN_USE` (a previous process of the same id has not expired yet) retry
   with backoff. Stop on `HANDLERS_MISSING` or `PROTOCOL_VERSION`, and on `SESSION_REPLACED` from a claim.
2. **Claim** as many tasks as you have free slots. An empty answer means back off (`pollMillis` doubling to
   `maxPollMillis`). After any failed claim, and on the first claim of a session, send `"reconcile": true` with the
   ids of the tasks you are running: the API hands back what a lost reply claimed for you. Those tasks come back after a
   delay (one that became a failed attempt after its backoff, which can be short enough for the same answer), and each
   hand-back counts like a `release`: never leave out a task you are running, and do not reconcile on every claim.
3. **Clocks:** take the time the claim answer arrived. Give the task up (stop its handler, report nothing) at
   `received + leaseRemainingMillis - heartbeatMillis` unless a renewal moved it; the attempt deadline is
   `received + timeoutRemainingMillis`. Do not start a task whose give-up time has already passed: release it with
   `stale_claim`.
4. **Heartbeat** every `heartbeatMillis`, all held leases in one call (an empty call when idle keeps the session alive).
   After `renewed`, the give-up time is `callStart + leaseRemainingMillis - heartbeatMillis`. On any other result stop
   the handler and drop the task.
5. **Report** with `complete` or `fail`, carrying buffered log lines. Repeat a call that failed in transport or with
   `429`/`5xx` until the give-up time; after it, leave the task to the reaper. A repeated `complete` or `fail` gets the
   answer of the first one (`replayed`); a repeated `release` answers `lease_lost`, which also means "done". When a
   success answers `readied` above 0 it made tasks claimable: claim right away instead of waiting for the next poll.
   Send the log batches of a task one after the other, with rising `seq`, and the outcome after the last of them: once
   the outcome's own lines are stored, a late batch is answered as replayed and not written.
6. **Shut down** gracefully: stop claiming, let tasks finish within a grace period, release the rest with `shutdown`
   (each release is delayed and counted; the fourth since the last counted attempt becomes a failure), end the
   session.

A task handed back four times since its last counted attempt, by `release`, by reconciling or both, has spent one
attempt: it is retried after its backoff or moved to the dead-letter queue, with an error that says so. One lost reply
or one restart normally costs no attempt. The exception is a claim that the API finishes only after the worker gave up
on it and reconciled: nobody works on its tasks, and unless a later reconciling claim hands them back their leases
expire, which spends an attempt. A worker that keeps losing claim answers, or a task that kills its worker each time,
shows up in the task's log and in the API's warning "Workers of credential ... handed back ...", logged at most once per
minute and credential.

## Conformance

- **Contract:** the API's contract test checks that the routes of the worker port are the operations of the OpenAPI
  document and that the test client's traffic validates against it.
- **Handler vectors:** `conformance/handlers/*.json` hold inputs and expected outputs or messages; the Java handlers
  (`SharedHandlerVectorsTest`) and the Go handlers (`go test ./internal/handler`) run the same files.
- **Scenarios:** the Gradle module `conformance` starts PostgreSQL, the API and workers as processes and checks each
  scenario's declared end state: a happy DAG, a crash mid-task, a pause past the lease, a duplicate completion, a
  cancellation, retries to the dead-letter queue, fan-out and join, an attempt timeout (also of a worker that only
  heartbeats), a graceful shutdown, a lost claim reply and lost replies of log batches and outcomes. Run it with Docker and Go:

  ```sh
  ./gradlew :conformance:test -Pconformance                       # Go-only and mixed fleets
  ./gradlew :conformance:test -Pconformance -Pfleets=go,mixed,java
  ./gradlew :conformance:test -Pconformance -PgoWorker=/path/to/another-worker
  ```

  `-PgoWorker` runs the suite against any binary that reads the [settings](#settings) below and prints a line
  containing `"msg":"registered"` once its session exists, so a worker in another language can be checked the same
  way.

## Handlers of the Go worker

| Handler | Behaviour | Difference from the Java worker |
|---|---|---|
| `echo` | Output is the input, unchanged; logs `echo`. | Exact: the Java worker reads decimals as `double`. |
| `sleep` | Waits `input.millis` (an integer from 0 to 3,600,000); `{"sleptMillis": n}`. | None. |
| `fail.randomly` | Fails with probability `input.p` (0 to 1, default 0.5); otherwise `{"failed": false}`. | Another random sequence for the same seed. |
| `collect` | The outputs of a join's fan-out children in index order. | None. |

Error texts are the Java worker's messages without the exception type the Java worker puts in front of them.

## Settings

Go worker (environment):

| Variable | Default | Meaning |
|---|---|---|
| `FLOWYARD_WORKER_API_URL` | (required) | Base URL of the worker API. |
| `FLOWYARD_WORKER_CREDENTIAL` / `FLOWYARD_WORKER_CREDENTIAL_FILE` | (one required) | The `fyw_` token, or a file holding it; never logged. |
| `FLOWYARD_WORKER_ID` | host name | The instance part of the worker id. |
| `FLOWYARD_WORKER_CONCURRENCY` | 8 | Slots (at most the server's `maxClaimBatch`, 32). |
| `FLOWYARD_WORKER_SHUTDOWN_GRACE` | 20s | Time in-flight tasks may finish after `SIGTERM`. |
| `FLOWYARD_WORKER_API_INSECURE` | false | Allow plain `http://` to a non-loopback host. |
| `FLOWYARD_WORKER_API_CA_FILE` | none | Extra CA certificates (PEM). |
| `FLOWYARD_WORKER_RANDOM_SEED` | none | Seed of `fail.randomly`. |
| `FLOWYARD_MANAGEMENT_PORT` | 9466 | `/metrics` and `/healthz` (no authentication, never publish); -1 disables. |

The leader deletes old receipts of repeated calls (table `worker_lease_receipt`) every 60 s, in the loop
`worker-receipts` of `flowyard_leader_loop_last_pass_timestamp_seconds`, also on a replica whose worker API is off.

API (`flowyard.worker-api.*`, environment `FLOWYARD_WORKER_API_*`): `enabled` (false), `port` (8082), `address`
(127.0.0.1), `db-pool-size` (8), `lease-duration` (30s), `heartbeat-interval` (10s), `poll-interval` (200ms),
`max-poll-interval` (2s), `bootstrap-token`, and the limits above (`requests-per-second`, `max-log-lines-per-second`,
`max-log-lines-per-attempt`, `max-auth-failures-per-second`, `max-auth-delayed`, `max-large-bodies` 4, `max-connections`
512, `max-output-bytes` 4 MiB, `max-request-bytes` 1 MiB).

## What is not there yet

`http.call` in Go; routing tasks to worker pools (custom handlers in other languages); tenant- or handler-scoped
credentials; claims that wait on the server until a task is ready; remote chaos kills; tracing in the Go worker (it
forwards the task's `traceparent` only). See [ADR 0012, Deferred](adr/0012-polyglot-worker.md#deferred-from-m8).
