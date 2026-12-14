# Observability

Flowyard exposes Prometheus metrics from the API and every worker, and OpenTelemetry traces that follow a run from
the API request that created it to every task attempt on the workers. The `observability` compose profile adds a
collector, Prometheus, Tempo and Grafana with a provisioned dashboard.

## Starting the profile

```bash
docker compose --profile observability up -d --build --wait            # one worker
docker compose --profile observability up -d --build --wait --scale worker=3
```

| What | Where | Notes |
|---|---|---|
| Grafana | <http://127.0.0.1:3001> | Anonymous viewer; dashboard *Flowyard* (folder Flowyard) is the home page. Admin login `admin` / `GRAFANA_ADMIN_PASSWORD`. |
| Prometheus | <http://127.0.0.1:9090> | Scrapes every 5 s; finds every worker replica through DNS. |
| Tempo | inside the compose network (`tempo:3200`) | Query it through Grafana (Explore, data source *Tempo*). |
| OTel collector | inside the compose network (`otel-collector:4317`) | Receives OTLP gRPC (and HTTP on 4318), forwards to Tempo. |

Without the profile (`docker compose up`) none of these containers exist and tracing is off. Metrics are always
available on the management ports. `docker compose --profile observability down -v` removes the profile's
containers too.

Configuration files: `observability/otel-collector.yaml`, `observability/prometheus.yml`, `observability/tempo.yaml`,
`observability/grafana/provisioning/` (data sources `prometheus` and `tempo` by uid, dashboard provider) and
`observability/grafana/dashboards/*.json`. Tempo keeps traces on the container's disk: a demo store, emptied when
the container is recreated.

## Management port

Each service serves `GET /actuator/prometheus` on its own management port: API `9464`, worker `9465`
(`FLOWYARD_MANAGEMENT_PORT`; negative turns it off). It is a separate, minimal HTTP server, not the application
server:

- it has **no authentication**, so it is never published on the host; only the compose network (Prometheus) reaches
  it ([deployment.md](deployment.md#network-exposure));
- the application port is unchanged: its actuator still serves only `health` and `info`, and every other route,
  `/actuator/prometheus` included, still needs the operator token and then answers 404.

## Metrics

Names as Prometheus shows them. Worker meters carry a `worker_id` label and a `worker_kind` label (`java`, or `go` for
the Go worker of [polyglot-worker.md](polyglot-worker.md), which exports the Java worker's claim, completion,
heartbeat, busy-slot, queue-wait and task-duration meters with the same names and bucket boundaries on its own
management port, `9466`, at `/metrics`). With the worker API on, the API adds
`flowyard_worker_api_requests_seconds{call, result}` (every worker API call; a claim is `claimed`, `empty` or `capped`; `result` is the task result or the HTTP
status class) and `flowyard_worker_api_rejected_total{reason}` (`unauthorized`, `auth_throttled`, `rate_limited`,
`too_large`, `invalid`, `log_budget`, `large_bodies`,
`log_rate`), `flowyard_worker_api_claim_wait_seconds{mode}` and `flowyard_worker_api_claim_transaction_seconds{mode}`
(`parallel`, or `serialised` when a credential's workers have more slots than its `maxLeases`), and the `hikaricp_*`
meters of the worker API's own pool with `pool="worker-api"`. A growing `hikaricp_connections_acquire_seconds` there
means the pool is the limit. The API may run as several replicas
([deployment.md](deployment.md#several-api-replicas)), each scraped on its own: per-replica counters (reaper,
retries, events) are summed as before, the database gauges are exported by the control-plane leader only and are
aggregated with `max by (state)`, so the seconds in which two replicas overlap during a failover cannot double a
value. Every service also has the standard JVM, process, HikariCP and `http_server_requests_seconds`
meters. All histograms publish buckets (`_bucket`, `_count`, `_sum`), so quantiles are computed in Prometheus with
`histogram_quantile` and aggregate correctly over workers.

### API

| Metric | Type | Meaning |
|---|---|---|
| `flowyard_tasks{state}` | gauge | Task instances per state (`PENDING`, `READY`, `RUNNING`, `SUCCEEDED`, `DEAD`, `CANCELLED`, `UPSTREAM_FAILED`, `FAILED_RETRYABLE`). Every state has a series. Leader only. |
| `flowyard_runs{state}` | gauge | Runs per state. Leader only. |
| `flowyard_dead_letters` | gauge | Rows in the dead-letter queue. Leader only. |
| `flowyard_workers{worker_kind}` | gauge | Live worker processes ([`GET /workers`](api.md#workers)): `go` and `other` for sessions of the worker API by the kind they registered with, `java` for processes registered by a direct database connection. No other label value exists, whatever a worker calls itself. Java workers older than the registry do not register and are not counted. Leader only. |
| `flowyard_reaper_reclaimed_total` | counter | Expired leases the lease reaper reclaimed (retried or dead-lettered). |
| `flowyard_sweep_repairs_total` | counter | Repairs made by this replica's safety sweep (promotions, upstream failures, finished runs); grows on the leader only. |
| `flowyard_retries_scheduled_total{kind}` | counter | Retries scheduled by the shared retry policy, by failure kind. The API counts `LEASE_EXPIRED` (reaper); workers count `HANDLER_ERROR` and `ATTEMPT_TIMEOUT`. Sum over jobs for the total. |
| `flowyard_sse_subscribers` | gauge | Open event streams (`GET /events`). |
| `flowyard_events_published_total` | counter | Events handed to the event stream fan-out. |
| `flowyard_events_poll_seconds` | histogram | Duration of one event outbox poll; recorded only while streams are open (every 20 ms then). |
| `flowyard_events_batch_size` | histogram | Outbox rows delivered by one poll. |
| `flowyard_events_resync_total` | counter | `stream.resync` events sent: the event reader reconnected (connection lost, database restarted), connected for the first time when streams were already open, or did not poll for half the cleanup interval. |
| `flowyard_events_outbox_oldest_seconds` | gauge | Age of the oldest `event_outbox` row, refreshed by every cleaner pass (10 s) on every replica. Stays near the 30 s retention; growth means the leader's cleaner is not keeping up or did not run. |
| `flowyard_leader{instance_id}` | gauge | 1 while this replica's leadership term is current, else 0. `sum(flowyard_leader)` is 1 in a healthy cluster. |
| `flowyard_leader_epoch` | gauge | Epoch of the current term, 0 on a standby; `max` is the cluster's epoch. |
| `flowyard_leader_acquisitions_total` | counter | Terms this replica started. |
| `flowyard_leader_losses_total{reason}` | counter | Terms it lost: `connection`, `deposed`, `shutdown`. |
| `flowyard_leader_loop_last_pass_timestamp_seconds{loop}` | gauge | Unix time of the last finished pass of `reaper`, `sweep`, `outbox-cleaner`, `gauges`, `worker-registry` (deletes workers not heard of for an hour, every 60 s), `worker-receipts` (old receipts of worker API calls) and the other leader loops on this replica (a series appears with the loop's first pass). |

The control-plane labels are `instance_id` and `loop` because Prometheus owns `instance` and `job`.

The four database gauges are refreshed in the background by the control-plane leader, never on a scrape (a scrape
only reads memory), on two schedules so the frequent refresh stays cheap however long the history grows. They are
registered when a term begins and removed when it ends, so a standby exports no such series:

| Series | Refreshed every | Query cost |
|---|---|---|
| `flowyard_tasks` for `PENDING`, `READY`, `RUNNING`, `FAILED_RETRYABLE`; `flowyard_runs` for `PENDING`, `RUNNING`; `flowyard_dead_letters` | `FLOWYARD_METRICS_REFRESH_INTERVAL` (default 5 s) | Index-only scans of partial indexes that hold just the active rows (`ix_task_instance_active_state`, `ix_run_active_state`, migration V8), so the cost follows the work in flight; the dead-letter count reads the queue itself, which shrinks on requeue. |
| `flowyard_workers` | `FLOWYARD_METRICS_REFRESH_INTERVAL` (default 5 s) | Reads the two small registry tables, one row per worker process of the last hour. |
| `flowyard_tasks` for `SUCCEEDED`, `DEAD`, `CANCELLED`, `UPSTREAM_FAILED`; `flowyard_runs` for `SUCCEEDED`, `FAILED`, `CANCELLED` | `FLOWYARD_METRICS_TERMINAL_REFRESH_INTERVAL` (default 60 s) | Exact counts that scan the history; they may lag by up to the interval. |

The active series are what queue-depth alerts and dashboards use and are at most one short interval old. For
throughput, prefer `rate(flowyard_claimed_tasks_total[...])` over differences of the terminal gauges, which move in
steps of the slower interval. Both schedules run once when a term begins. A failed refresh keeps the last values.

The registry tables are `UNLOGGED`: they are empty after a crash of the database server and after a failover to a
standby. A Java worker is back with its next report, within `FLOWYARD_WORKER_REPORT_INTERVAL` (10 s), however busy it is.
A remote worker registers again only when a claim tells it that its session is gone, and it claims only with a
free slot; its heartbeats go on meanwhile and do not bring it back. `flowyard_workers` therefore misses a remote
worker whose slots are all busy until its next claim, which takes as long as its shortest running task. An idle one is
back within seconds. An alert on this gauge needs a `for` longer than the usual tasks, or a second look at
`flowyard_worker_slots_busy`, which the workers export themselves.

The gauge and `GET /workers` judge a session by the `flowyard.worker-api.heartbeat-interval` of the replica that reads it,
so set the same interval on all replicas, also on those whose worker API is off.

### Worker

| Metric | Type | Meaning |
|---|---|---|
| `flowyard_claim_duration_seconds` | histogram | Latency of the claim statement (one statement claims up to the free slots). |
| `flowyard_claimed_tasks_total` | counter | Tasks claimed. |
| `flowyard_task_duration_seconds{handler,outcome}` | histogram | One attempt from its claim to its recorded outcome. `outcome`: `succeeded`, `failed`, `timeout`, `lost_lease`, `cancelled`, or `released` (handed back without a failure: shutdown, database outage, a claim too old to start). |
| `flowyard_task_queue_wait_seconds{handler}` | histogram | Time a task was claimable before it was claimed (`claim time - available_at`). |
| `flowyard_heartbeats_total{result}` | counter | Lease renewals: `ok`, `lost` (another party owns the task, or the run was cancelled), `error` (the call failed). |
| `flowyard_worker_slots_busy` | gauge | Task slots running a task (out of `FLOWYARD_WORKER_CONCURRENCY`). |

### Example queries

```promql
# Queue depth: claimable tasks, and work not yet finished (leader-only gauges: max by state, then sum)
max by (state) (flowyard_tasks{state="READY"})
sum(max by (state) (flowyard_tasks{state=~"READY|RUNNING|PENDING"}))

# Claim latency p50 / p99 over all workers
histogram_quantile(0.50, sum by (le) (rate(flowyard_claim_duration_seconds_bucket[1m])))
histogram_quantile(0.99, sum by (le) (rate(flowyard_claim_duration_seconds_bucket[1m])))

# Task duration p99 per handler (successful attempts)
histogram_quantile(0.99, sum by (le, handler) (rate(flowyard_task_duration_seconds_bucket{outcome="succeeded"}[5m])))

# Retries per second, by kind (API and workers together)
sum by (kind) (rate(flowyard_retries_scheduled_total[1m]))

# Dead-letter queue size
max(flowyard_dead_letters)

# Live workers by kind (leader-only gauge)
max by (worker_kind) (flowyard_workers)

# Throughput (claims per second) and its split by worker
sum(rate(flowyard_claimed_tasks_total[1m]))
sum by (worker_id) (rate(flowyard_claimed_tasks_total[1m]))

# Queue wait p99 and busy slots
histogram_quantile(0.99, sum by (le) (rate(flowyard_task_queue_wait_seconds_bucket[1m])))
sum by (worker_id) (flowyard_worker_slots_busy)

# Control plane: leaders (1 when healthy; alert when != 1 for 30 s), handovers in the last hour, and the time since
# each leader-only loop last finished a pass (its peak during a failover is the time nobody did the work)
sum(flowyard_leader)
sum(increase(flowyard_leader_acquisitions_total[1h]))
time() - max by (loop) (flowyard_leader_loop_last_pass_timestamp_seconds)
```

Grafana's dashboard has a "Control plane" row with these: a state timeline of `flowyard_leader` by `instance_id`,
the leader count (green at 1), the handovers and the seconds since the last pass per loop. The log lines
`Leadership acquired: epoch N` and `Leadership lost (reason)` mark every handover.

## Tracing

One trace per run creation request:

```
POST /workflows/{name}/runs        (API, HTTP server span)
└─ run create                      (API: transaction that writes run, tasks, edges)
   ├─ task extract                 (worker, CONSUMER span, one per attempt)
   │  ├─ db claim                  (the claim statement that picked the task up)
   │  └─ db complete               (fenced success or failure, child promotion, retry policy)
   ├─ task transform-a
   ...
```

- The API stores the W3C `traceparent` of the `run create` span with every task (`task_instance.trace_parent`,
  migration V6). The worker starts each attempt's span `task <taskKey>` as a child of it, so the trace reaches from
  the request to every task, on whichever worker it runs, across retries. Attributes: `flowyard.run.id`,
  `flowyard.task.id`, `flowyard.task.key`, `flowyard.task.attempt`, `flowyard.task.handler`, `flowyard.worker.id`,
  `flowyard.task.outcome`; failed, timed-out and lost attempts have error status.
- A caller that sends a `traceparent` header has the API spans, and so the tasks, join its trace.
- The worker records the claim and completion statements as client spans; the task span starts at the claim. Task
  log writes and heartbeats are not traced (heartbeats are counted in `flowyard_heartbeats_total`).
- A task requeued from the dead-letter queue keeps the trace of the run that created it.
- Health probes and the API's scheduler loops (reaper, sweep, gauge refresh) are not traced: they would bury the
  requests that matter.

In Grafana: Explore, data source *Tempo*, search by service `flowyard-api` or `flowyard-worker`, or TraceQL such as
`{span.flowyard.run.id = "<run id>"}`.

### Switching it on and off

Export follows the standard `OTEL_EXPORTER_OTLP_ENDPOINT` variable:

| Variable | Effect |
|---|---|
| `OTEL_EXPORTER_OTLP_ENDPOINT` unset or empty | Tracing off: nothing is sampled, recorded, exported or stored with tasks (`trace_parent` stays NULL). The default outside compose and in tests. |
| `OTEL_EXPORTER_OTLP_ENDPOINT=http://host:4317` | Every span sampled and exported over OTLP. |
| `OTEL_EXPORTER_OTLP_PROTOCOL` | `grpc` (default) or `http/protobuf` (then use port 4318; `/v1/traces` is appended). |
| `OTEL_TRACES_SAMPLER_ARG` | Sampling probability, default `1.0`. A worker continues the sampling decision of the stored context. |
| `FLOWYARD_TRACING_OPTIONAL_COLLECTOR=true` | The collector is optional: if the endpoint's host does not resolve at startup, tracing stays off as if the endpoint were unset. |

`docker-compose.yml` gives the API and the workers `OTEL_EXPORTER_OTLP_ENDPOINT=http://otel-collector:4317` with the
optional-collector switch. The collector exists only with the `observability` profile (and starts before them), so
`docker compose up` has tracing off and `docker compose --profile observability up` has it on, with one service
definition. A service started before the collector keeps tracing off until it restarts.

### Why Micrometer Tracing and not the Java agent

Spring Boot's own tracing (Micrometer Tracing with the OpenTelemetry bridge and the OTLP exporter) is a few library
dependencies, configured like the rest of the application and visible in the code. It already produces the HTTP
server spans; the spans Flowyard needs beyond those (run creation, task attempts continuing a context read from a
database row, the claim and completion statements) are a few explicit lines with the OpenTelemetry API. The Java
agent instruments everything it recognises by bytecode rewriting: heavier at startup, a separate artifact to ship in
every image, and it would still need the manual task spans, because the link between API and worker goes through a
table, not a request.

## Verification

- `ObservabilityIT` (API): the stored `traceparent` names the `run create` span, which is a child of the HTTP span,
  itself a child of the caller's `traceparent`; the management port serves the metrics without a token; the
  application port does not serve them.
- `WorkerTelemetryIT` (worker): after a run, the counters, histograms and gauge have the expected values under their
  Prometheus names; the task span's parent is the stored context and the claim and completion spans are its
  children (in-memory span exporter).
- `StopWorkerContainerIT` (container test): a real worker process scraped on its management port, then stopped with
  SIGTERM ([deployment.md](deployment.md#graceful-shutdown)).
- `StandbyIT` (API): a leader and a standby as two application contexts on one database; only the leader exports the
  database gauges, the standby still exports the outbox age and `flowyard_leader{instance_id="..."} 0.0`; after the
  takeover the roles are swapped.

## Trigger metrics

The API exports trigger metrics on its management port along with the other API metrics. Firing and webhook request counters are per replica; leader-only gauges are registered by the current control-plane leader. Prometheus queries can aggregate these across API replicas.

| Metric | Type | Meaning |
|---|---|---|
| `flowyard_trigger_firings_total{kind,source,outcome}` | counter | Committed firing rows, including started, skipped and failed outcomes. |
| `flowyard_trigger_missed_slots_total{policy}` | counter | Missed cron slots handled under each missed-run policy. |
| `flowyard_trigger_fire_delay_seconds` | histogram | Delay from a scheduled slot to its firing. |
| `flowyard_trigger_overdue_seconds` | gauge, leader only | Age of the oldest due cron slot; zero when none is overdue. |
| `flowyard_triggers{kind,state}` | gauge, leader only | Enabled and paused triggers by kind. |
| `flowyard_trigger_secrets_stale` | gauge, leader only | Webhook secrets still wrapped with a previous key; wait for zero before removing that key. `NaN` (unknown) from the start of a leader term until that term has counted, so a new leader never shows a stale zero. |
| `flowyard_webhook_requests_total{result}` | counter | Webhook requests by `result`: `accepted`, `failed`, `duplicate`, `unauthorized`, `key_mismatch`, `stale`, `too_large`, `bad_request`, `unsupported_media_type`, `paused`, `rate_limited`, `throttled` and `busy`. |

The Grafana *Flowyard* dashboard has a **Triggers** row with firings per minute by outcome, p99 scheduled fire delay, overdue seconds and webhook requests by result. A sustained `flowyard_trigger_overdue_seconds` above 120 seconds can indicate that the trigger loop is falling behind; also check the API leader and loop pass metrics in the Control plane row.