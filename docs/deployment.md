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

- The API (`8080`) and the dashboard (`3000`) are published on `127.0.0.1` only. To serve other machines, put a
  reverse proxy with TLS in front of them; the token travels in a header and must not cross a network in clear text.
- PostgreSQL is not published at all; only the services on the compose network reach it.
- The worker's actuator (`8081`) is not published either.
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
4. exits.

The worker's `stop_grace_period` is 35 s, longer than steps 2 and 3 together, so Docker never has to SIGKILL it. Keep
it above `FLOWYARD_WORKER_SHUTDOWN_GRACE` + 11 s when changing either. Should a worker be killed anyway (SIGKILL, a
crash, a lost host), its tasks come back through the lease reaper after their lease expires. The container test
`StopWorkerContainerIT` checks this path against a real worker process: `docker stop` with the 35 s period, the task
back in `READY` with its attempt not counted, and the process gone well before the period ends.

The API stops its event streams first, then lets running requests finish (Spring's graceful shutdown).

