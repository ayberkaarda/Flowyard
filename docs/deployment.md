# Deployment notes (docker compose)

`docker compose up -d --build --wait` starts PostgreSQL, the API, the worker and the web dashboard. The defaults
are meant for one machine; read this before the stack is reachable by anyone else.

## Secrets to change

| Variable | Used for | Default |
|---|---|---|
| `FLOWYARD_API_TOKEN` | Operator token for every API route and the dashboard sign-in ([api.md](api.md#authentication)) | `flowyard-local-dev-token-change-me` |
| `FLOWYARD_DB_APP_PASSWORD` | Role `flowyard_app` (API and worker at runtime) | `flowyard-app-change-me` |
| `FLOWYARD_DB_OWNER_PASSWORD` | Role `flowyard_owner` (schema owner, Flyway migrations) | `flowyard-owner-change-me` |
| `FLOWYARD_DB_SUPERUSER_PASSWORD` | Bootstrap superuser `postgres` (init script, healthcheck) | `flowyard-superuser-change-me` |
| `GRAFANA_ADMIN_PASSWORD` | Grafana `admin` login (`observability` profile only) | `flowyard-grafana-change-me` |

The API logs a loud warning at startup while the default token is in use. Set them in the environment or in a
`.env` file next to `docker-compose.yml`. The database passwords are applied
when the data volume is first initialised; changing them later means `ALTER ROLE ... PASSWORD` or a fresh volume.

## Network exposure

- The API (`8080`, not published with `compose.ha.yml`) and the dashboard (`3000`) are published on `127.0.0.1` only. To serve other machines, put a
  reverse proxy with TLS in front of them; the token travels in a header and must not cross a network in clear text.
- PostgreSQL is not published at all; only the services on the compose network reach it.
- The worker's actuator (`8081`) is not published either.
- The worker API (`8082`, off unless `FLOWYARD_WORKER_API_ENABLED=true`, [polyglot-worker.md](polyglot-worker.md)) is
  bound inside the API container and only exposed to the compose network. Outside compose it binds to
  `FLOWYARD_WORKER_API_ADDRESS` (default `127.0.0.1`). As soon as it is reachable from outside the host or a private
  network, put a TLS reverse proxy in front of it. Worker credentials travel in a header; change or revoke the
  public compose bootstrap credential (`FLOWYARD_WORKER_API_BOOTSTRAP_TOKEN`) before anyone else can reach the port.
  With the worker API on, each API replica opens up to 8 more database connections (`FLOWYARD_WORKER_API_DB_POOL_SIZE`). Fleets of very
  short tasks finish somewhat more per second with 16; count them against PostgreSQL's `max_connections` (100 by
  default) together with 20 per Java worker.
- The management ports (API `9464`, worker `9465`) serve the Prometheus scrape (`/actuator/prometheus`) **without
  authentication**. They are only reachable inside the compose network and must never be published; scrape them
  from a Prometheus on the same private network ([observability.md](observability.md)). A negative
  `FLOWYARD_MANAGEMENT_PORT` turns them off.
- With the `observability` profile, Grafana (`3001`) and Prometheus (`9090`) are published on `127.0.0.1` only.
  Grafana lets anonymous visitors view dashboards; set `GRAFANA_ADMIN_PASSWORD` before anyone else can reach it.

### Database access

For debugging, publish PostgreSQL on loopback with an override file that is not committed, for example
`compose.db-port.yml`:

```yaml
services:
  postgres:
    ports:
      - "127.0.0.1:55432:5432"
```

`docker compose -f docker-compose.yml -f compose.db-port.yml up -d`, then connect as `flowyard_app` (or the owner
for schema work). Without an override, `docker compose exec postgres psql -U postgres -d flowyard` works too.

## Database roles

`scripts/db/init-roles.sh` runs once, when the postgres image initialises an empty volume:

- `flowyard_owner` owns the database and the `public` schema. The API runs the Flyway migrations with it
  (`SPRING_FLYWAY_USER` / `SPRING_FLYWAY_PASSWORD`). It is not a superuser and cannot create roles or databases.
- `flowyard_app` is what the API and the worker connect with (`FLOWYARD_DB_USER` / `FLOWYARD_DB_PASSWORD`). Default
  privileges give it `SELECT, INSERT, UPDATE, DELETE` on the tables the owner creates and `USAGE` on their sequences
  (for `bigserial` ids); functions keep PostgreSQL's default `EXECUTE` for everyone. It can connect only to the
  `flowyard` database (`CONNECT` on `postgres` and `template1` is revoked from `PUBLIC`), cannot create temporary
  tables, change the schema or truncate tables, and has no access to Flyway's `flyway_schema_history`: the Flyway
  callback `api/src/main/resources/db/migration/afterMigrate.sql` revokes every grant on it to other roles after each
  migrate (it is not a versioned migration).
- `postgres`, the image's bootstrap superuser, is used only by that script and the healthcheck.

Outside compose (and in the Testcontainers tests) a single role may do both jobs: without `SPRING_FLYWAY_USER` the
migrations run with the datasource user. That role should still not be a superuser.

An existing volume from before these roles keeps its old `flowyard` superuser and the init script does not run on
it. Recreate it (`docker compose down -v`, which deletes the data) or create the two roles by hand with the script's
statements and transfer ownership (`REASSIGN OWNED BY flowyard TO flowyard_owner`).

## Slow disks

Claims, log lines and completions are short transactions, and each waits until PostgreSQL has flushed its WAL. When
the disk takes 200 ms for one flush, all workers pause for those 200 ms, then go on; running handlers are not
interrupted. The pause is as long as the stall, not longer
([ADR 0010](adr/0010-fair-scheduling.md#pauses-of-the-whole-pool)).

- **Recognise it.** Many sessions of `flowyard-worker` in `LWLock:WALWrite` and one in `IO:WALSync`, at the same
  moment on every worker. `SELECT pid, wait_event_type, wait_event, query FROM pg_stat_activity WHERE state =
  'active'` shows it while it lasts. With `track_wal_io_timing = on`, `wal_sync_time / wal_sync` in `pg_stat_wal` gives
  the mean flush time; a mean hides single stalls, so also time flushes on the WAL's own file system, for example with
  `pg_test_fsync` or `fio` with `fdatasync`.
- **Fix it.** Put the WAL (`pg_wal`) on storage with low and steady flush latency: a drive with power-loss protection
  or a battery-backed controller. Consumer drives, and Docker Desktop's virtual disk on top of one, can stall for
  hundreds of milliseconds after minutes of sustained writes. Keep other heavy writers off that drive.
- **Do not** turn off `fsync`: a crash can corrupt the database. `synchronous_commit = off` hides the pauses but loses
  the last commits in a crash, so tasks already recorded as done run again. Flowyard sets it only for the task log
  lines written by the worker API ([polyglot worker](polyglot-worker.md)), never for claims or outcomes.

## Several API replicas

The API can run as several replicas ([ADR 0007](adr/0007-highly-available-control-plane.md)). Exactly one is the
control-plane leader (lease reaper, safety sweep, outbox cleanup, database gauges); every replica serves REST and
event streams. The override file `compose.ha.yml` runs two API replicas and two workers:

```bash
docker compose -f docker-compose.yml -f compose.ha.yml up -d --build --wait
API_URL=http://127.0.0.1:3000/api bash scripts/smoke.sh
bash scripts/failover-demo.sh
```

- A published host port cannot be shared by two containers, so the override removes the API's port
  (`ports: !reset []`, Docker Compose 2.24 or later). The API is reached through the dashboard's proxy,
  `http://127.0.0.1:3000/api`.
- The proxy (`web/nginx.conf`, nginx 1.27.3 or later for `resolve`) re-resolves the service name `api` every 2 s
  (Docker's DNS answers one address per replica) and balances with `least_conn`, so a replica that comes back gets
  the new streams. There are no sticky sessions: a stream ticket works on every replica, and a client whose stream
  drops fetches a new ticket and reconnects to whichever replica answers.
- Failover is transparent for idempotent requests: a `GET` or `HEAD` whose replica cannot be reached (500 ms connect
  timeout), times out or answers `502`/`503`/`504` is tried on another replica (at most 3 attempts within 5 s), and
  a replica that failed is skipped for 2 s. A `POST` is only tried elsewhere when it never reached a replica, so it
  is never sent twice.
- The healthcheck stays `/actuator/health` and does not depend on leadership: a standby is fully ready.
- `GET /cluster` lists the replicas and names the leader; every authenticated response carries
  `X-Flowyard-Instance` ([api.md](api.md#cluster)). The instance id defaults to the host name, which is the container
  id in compose, so `docker kill <instanceId>` stops that replica.

Rules for several replicas:

- the same operator token everywhere (it derives the key that signs stream tickets);
- the same `FLOWYARD_EVENTS_OUTBOX_CLEANUP_INTERVAL` everywhere (each event reader's stall threshold is half of its
  own interval) and the same `FLOWYARD_CHAOS_ENABLED`;
- replicas are replaced together when a migration changes what an older build reads; Flyway serializes migrations
  of replicas that start together;
- each replica uses 12 database connections (pool 10, event reader, leader election). The election needs a direct
  connection or a session-mode pooler; behind a transaction-mode pooler run a single replica with
  `flowyard.leader.enabled=false`.

Handover: about a second after a replica dies or stops, at most 7 s after it freezes or loses the network (the
database ends its silent session after 6 s); see [execution-model.md](execution-model.md#control-plane). During a
handover running tasks continue (workers only need PostgreSQL); only reclaims of crashed workers' tasks and the
sweep wait. Watch it in Grafana's "Control plane" row or in the logs (`Leadership acquired: epoch N`,
`Leadership lost (reason)`).

`scripts/failover-demo.sh` starts a run, kills a worker that holds a task and the leader replica, prints the time
until the other replica leads (it fails above 5 s) and waits for the run to succeed. A container stopped with
`docker kill` counts as stopped by hand, so its restart policy does not bring it back; the script starts it again
and shows it as standby.

## Restarts

API, worker and web restart automatically (`restart: unless-stopped`) after a crash, for example an out-of-memory
exit. Tasks of a worker that died are reclaimed by the lease reaper ([execution-model.md](execution-model.md#lease-reaper)).

## Graceful shutdown

`docker compose stop` (or `down`, or a redeploy) sends SIGTERM. The worker then:

1. stops claiming new tasks;
2. waits up to `FLOWYARD_WORKER_SHUTDOWN_GRACE` (default 20 s) for in-flight tasks to finish and record their
   outcome;
3. interrupts the tasks still running and hands them back as `READY` with a fenced release, without spending an
   attempt (about 1 s per handler to stop, 10 s at most in total), so another worker picks them up at once instead
   of waiting for the lease to expire;
4. marks itself as ended in the worker registry ([`GET /workers`](api.md#workers)), which it waits for at most 2 s;
5. exits.

The worker's `stop_grace_period` is 35 s, longer than steps 2 to 4 together, so Docker never has to SIGKILL it. Keep
it above `FLOWYARD_WORKER_SHUTDOWN_GRACE` + 13 s when changing either. Should a worker be killed anyway (SIGKILL, a
crash, a lost host), its tasks come back through the lease reaper after their lease expires. The container test
`StopWorkerContainerIT` checks this path against a real worker process: `docker stop` with the 35 s period, the task
back in `READY` with its attempt not counted, and the process gone well before the period ends.

The API gives up the control-plane leadership first (its election connection closes, so a standby takes over within
a second while this replica still answers), then stops its event streams, then lets running requests finish
(Spring's graceful shutdown).


## Trigger secret and webhook path

Webhook triggers require operator authentication and a dedicated wrapping key. Generate a base64 key from 32 random bytes with `openssl rand -base64 32`, then set `FLOWYARD_TRIGGERS_SECRET_KEY` on every API instance. Keep the key in the deployment secret store; do not use the operator token. If the key is unset, webhook routes are unavailable, while cron triggers continue to work.

For wrapping-key rotation, configure the new value as `FLOWYARD_TRIGGERS_SECRET_KEY` and the old value as `FLOWYARD_TRIGGERS_SECRET_KEY_PREVIOUS` on every API instance. Wait until the leader has re-wrapped all stored webhook secrets and `flowyard_trigger_secrets_stale` is zero, then remove the previous-key setting. Keep the old key available until that completes. See [triggers.md](triggers.md#secret-and-wrapping-key-rotation) for webhook-secret rotation and recovery.

The dashboard proxy exposes hooks at `/api/hooks/{triggerId}` and forwards them to the API's `/hooks/{triggerId}` route. The nginx hook rule accepts only the exact `POST` path for a lowercase canonical UUID and refuses a query string; it preserves the raw request URI check before proxying. Keep this rule in `web/nginx.conf` when changing the proxy configuration. Requests to other `/hooks` paths do not gain unauthenticated access.