# ADR 0008: Triggers (cron schedules and webhooks)

Status: Proposed

## Context

Optional module M2: "cron schedules (with missed-run policy) and webhook/event triggers". Today a run starts only
when an operator calls `POST /workflows/{name}/runs` with the operator token. Two things are missing:

- **Schedules.** "Run `etl` every night at 02:00 Istanbul time", with a defined answer to "what happens to the
  02:00 run if the engine was down from 01:30 to 03:00".
- **Webhooks.** An outside system (a Git host, a form, another service) starts a run by an HTTP call. It cannot
  hold the operator token (one token can do everything), so it needs its own narrow credential, and the endpoint
  is reachable without the token.

What the existing design gives us:

- ADR 0007: any number of API replicas, exactly one leader; leader-only loops (`LeaderTask`) that check
  `term.isCurrent()` before every unit of work. Leadership is an optimisation, never a safety argument: a job must
  stay correct when two replicas run it at once for a few seconds.
- ADR 0005: every event is an `event_outbox` row written by the transaction that makes the change, by a database
  trigger; no `NOTIFY`.
- ADR 0004: the execution lock order (run row, then task rows in ascending `id`). Run creation
  (`RunService.create`) inserts run, tasks and edges in one transaction and takes no lock on existing rows.
- The database clock is the shared clock (ticket expiry, chaos window).

The rule that follows: **a schedule slot or a webhook delivery starts at most one run, guaranteed by the database
(row lock plus unique constraint), not by leadership; and every accept/reject decision that matters is taken under
that row lock with the database clock.**

## Decision

1. **One table of triggers, one table of firings.** `trigger_def` holds both kinds (`CRON`, `WEBHOOK`), each
   pointing at a workflow by name (and optionally a pinned version) with static run `params`. `trigger_firing` is
   the history: one row per started, skipped or failed firing, with the run it started.
2. **Exactly once per slot and per delivery.** Every firing happens in one transaction that first locks the trigger
   row (`FOR UPDATE`), takes its final decision under the lock, creates the run inside a JDBC savepoint, inserts the
   firing row and (scheduled firings only) moves `next_fire_at`. `UNIQUE (trigger_id, scheduled_for)` and
   `UNIQUE (trigger_id, dedupe_key)` are the backstop: two leaders, a handover or a retried transaction can never
   commit two runs for one slot or one delivery. A run-creation failure commits a `FAILED` row in the same
   transaction, without giving up the lock.
3. **The leader fires schedules.** A new leader-only loop `triggers` (ADR 0007 `LeaderTask`, interval 1 s, first
   pass at once on a new term) processes due cron triggers; one unit of work is one slot decision of one trigger
   (one transaction), and `proceed` is checked before every unit. "Now" is the database clock (`clock_timestamp()`).
   Firing transactions run with a statement timeout and an idle-in-transaction timeout, so a frozen former leader
   cannot hold a trigger row longer than a known bound.
4. **Cron syntax is Spring's `CronExpression`** for parsing and field matching (5-field standard expressions with
   seconds `0` prepended, 6-field expressions with seconds, the macros `@yearly @annually @monthly @weekly @daily
   @midnight @hourly`), but the mapping from wall-clock times to instants is Flowyard's own, deterministic rule
   ([Time zones and DST](#time-zones-and-dst)), implemented once (`CronSchedule`) and used by preview, scheduling
   and catch-up. The minimum interval (`min-cron-interval`, 10 s) is checked by an exact analysis of the expression,
   not by sampling, so the answer does not depend on when it is submitted.
5. **Missed-run policy per trigger**: `SKIP`, `RUN_ONCE` (default) or `RUN_ALL` (capped by `catchUpLimit`). A
   slot is *missed* when it is older than `now - misfire-threshold` (60 s) when the leader looks at it; a younger
   slot is late and fires normally. The threshold is validated at startup to exceed the worst handover plus the
   firing timeouts, so a failover never turns a slot into a missed one. The policy covers time the trigger was
   enabled but nobody fired; pausing is not downtime.
6. **`next_fire_at` is recomputed only when the schedule really changes**: on creation, on a change of expression
   or time zone, and on a disabled -> enabled transition, each decided under the row lock. Renames, params edits,
   policy edits and repeated resumes leave it alone. Manual firing never reads or moves it.
7. **Webhooks need no operator token, only a per-trigger secret**, and only on a deployment that enforces operator
   authentication and has a dedicated secret-wrapping key. `POST /hooks/{triggerId}` is handled by a dedicated
   ingress filter placed before any body buffering: throttle, header checks and a 64 KiB cap run before the body is
   read. The proxy checks the raw path as well. The caller signs `timestamp + "." + body` with HMAC-SHA256; the
   deduplication key is the hash of exactly those signed bytes, independent of which secret signed them, so one
   delivery is one firing also during a rotation. The final freshness and credential check happens under the row
   lock with the database clock and the current secret revision. Rejected requests write nothing.
8. **Secrets are generated by the server, shown once, stored encrypted** with AES-256-GCM under a required random
   key (`FLOWYARD_TRIGGERS_SECRET_KEY`). The operator token is never used as wrapping key (the compose default token
   is public). Without the key, webhooks are disabled; key rotation and recovery are defined.
9. **Payload mapping is declarative**: the whole body under one param (`bodyParam`, default `payload`) and/or
   selected values by JSON Pointer (`mappings`), merged over the trigger's static params.
10. **Live UI through the outbox**: events `trigger.changed` and `trigger.fired`, written by database triggers.
    Run-filtered streams receive trigger events only for their own run; stream-control and cluster-wide events stay
    broadcast.
11. **History pruning never deletes a receipt that a decision still depends on** (deduplication window, rate
    window).
12. **Additive contract**: new `/triggers` routes, `/hooks/{id}`, two events, an optional `trigger` field in
    `GET /runs/{id}`. See [Contract](#contract).

## Schema (migration `V13__triggers.sql`)

```sql
CREATE TABLE trigger_def (
    id                     uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    name                   text        NOT NULL UNIQUE CHECK (name ~ '^[a-z0-9][a-z0-9._-]{0,62}$'),
    kind                   text        NOT NULL CHECK (kind IN ('CRON', 'WEBHOOK')),
    workflow_name          text        NOT NULL CHECK (char_length(workflow_name) BETWEEN 1 AND 200),
    workflow_version       int         CHECK (workflow_version > 0),         -- null: latest at fire time
    params                 jsonb       NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(params) = 'object'),
    enabled                boolean     NOT NULL DEFAULT true,
    description            text        CHECK (char_length(description) <= 500),
    -- CRON
    cron_expression        text,                                             -- normalized 6-field form
    timezone               text,
    missed_run_policy      text        CHECK (missed_run_policy IN ('SKIP', 'RUN_ONCE', 'RUN_ALL')),
    catch_up_limit         int         CHECK (catch_up_limit BETWEEN 1 AND 100),
    next_fire_at           timestamptz,                                      -- earliest slot not yet handled
    -- WEBHOOK
    secret_enc             bytea,                                            -- nonce(12) || ciphertext || tag(16)
    secret_key_id          bytea       CHECK (octet_length(secret_key_id) = 8),
    secret_hint            text,                                             -- last 4 characters of the secret
    secret_revision        int         NOT NULL DEFAULT 0,                   -- +1 on every rotation
    secret_rotated_at      timestamptz,
    previous_secret_enc    bytea,
    previous_secret_key_id bytea       CHECK (octet_length(previous_secret_key_id) = 8),
    previous_secret_until  timestamptz,
    body_param             text        CHECK (body_param ~ '^[A-Za-z_][A-Za-z0-9_]{0,63}$'),
    mappings               jsonb       NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(mappings) = 'object'),
    rate_limit_per_minute  int         CHECK (rate_limit_per_minute BETWEEN 1 AND 600),
    created_at             timestamptz NOT NULL DEFAULT clock_timestamp(),
    updated_at             timestamptz NOT NULL DEFAULT clock_timestamp(), -- user changes only, never firings
    CONSTRAINT ck_trigger_def_cron CHECK (kind <> 'CRON' OR (cron_expression IS NOT NULL AND timezone IS NOT NULL
        AND missed_run_policy IS NOT NULL AND catch_up_limit IS NOT NULL AND secret_enc IS NULL)),
    CONSTRAINT ck_trigger_def_webhook CHECK (kind <> 'WEBHOOK' OR (secret_enc IS NOT NULL
        AND secret_key_id IS NOT NULL AND rate_limit_per_minute IS NOT NULL AND cron_expression IS NULL
        AND next_fire_at IS NULL))
);

-- The leader's scan: enabled cron triggers by due time.
CREATE INDEX ix_trigger_def_due ON trigger_def (next_fire_at) WHERE kind = 'CRON' AND enabled;

CREATE TABLE trigger_firing (
    id            bigserial   PRIMARY KEY,
    trigger_id    uuid        NOT NULL REFERENCES trigger_def (id) ON DELETE CASCADE,
    source        text        NOT NULL CHECK (source IN ('SCHEDULE', 'CATCH_UP', 'MANUAL', 'WEBHOOK')),
    scheduled_for timestamptz,                                  -- the cron slot; null for MANUAL and WEBHOOK
    dedupe_key    bytea       CHECK (octet_length(dedupe_key) = 32),   -- WEBHOOK only
    outcome       text        NOT NULL CHECK (outcome IN ('STARTED', 'SKIPPED', 'FAILED')),
    reason        text        CHECK (char_length(reason) <= 1000),
    missed_count  int         CHECK (missed_count >= 1),       -- slots this row stands for (missed rows only)
    run_id        uuid        UNIQUE REFERENCES run (id) ON DELETE SET NULL,
    leader_epoch  bigint,                                       -- term that wrote a SCHEDULE/CATCH_UP row
    fired_at      timestamptz NOT NULL DEFAULT clock_timestamp(),
    CONSTRAINT uq_trigger_firing_slot UNIQUE (trigger_id, scheduled_for),
    CONSTRAINT uq_trigger_firing_delivery UNIQUE (trigger_id, dedupe_key),
    CONSTRAINT ck_trigger_firing_run CHECK (run_id IS NULL OR outcome = 'STARTED')
);

-- History pages (newest first) and the webhook rate limit (firings of the last minute).
CREATE INDEX ix_trigger_firing_trigger ON trigger_firing (trigger_id, id DESC);
CREATE INDEX ix_trigger_firing_recent ON trigger_firing (trigger_id, fired_at);
```

`NULL`s are distinct in a unique constraint, so `MANUAL` rows (both keys null) never conflict, cron rows conflict on
the slot and webhook rows on the delivery. `run_id` becomes `NULL` only if a run is deleted (runs are not deleted
today).

Event functions (same file, ADR 0005 style, `flowyard_iso` for timestamps, no `NOTIFY`):

```sql
-- trigger.changed: user changes only. The firing loop moves next_fire_at without touching updated_at.
CREATE TRIGGER trigger_def_notify AFTER INSERT OR DELETE ON trigger_def
    FOR EACH ROW EXECUTE FUNCTION flowyard_notify_trigger();
CREATE TRIGGER trigger_def_notify_update AFTER UPDATE ON trigger_def
    FOR EACH ROW WHEN (OLD.updated_at IS DISTINCT FROM NEW.updated_at OR OLD.enabled IS DISTINCT FROM NEW.enabled)
    EXECUTE FUNCTION flowyard_notify_trigger();
-- trigger.fired: one per firing row, complete at insert (the row is inserted once, with its final values).
CREATE TRIGGER trigger_firing_notify AFTER INSERT ON trigger_firing
    FOR EACH ROW EXECUTE FUNCTION flowyard_notify_firing();
```

`flowyard_notify_trigger` derives `change`: `INSERT` -> `created`, `DELETE` -> `deleted`, `enabled` true -> false
`paused`, false -> true `resumed`, `secret_revision` changed -> `secret_rotated`, otherwise `updated`.
`flowyard_notify_firing` reads `name`, `kind` and `next_fire_at` of the trigger row (already updated in the same
transaction) for the payload. Payloads are in [Events](#events).

## Firing

### The transaction

All three paths (schedule, fire-now, webhook) use one service, `TriggerFiring`, built on `TransactionTemplate`s of
the existing `DataSourceTransactionManager` (`nestedTransactionAllowed` is true for it):

```
outer = TransactionTemplate(REQUIRED, READ COMMITTED)
outer:
  SET LOCAL statement_timeout = <firing-statement-timeout>                    -- 10 s
  SET LOCAL idle_in_transaction_session_timeout = <firing-idle-timeout>       -- 5 s
  SET LOCAL lock_timeout = <firing-lock-timeout>          -- 2 s; fire-now and webhook only (the loop uses SKIP LOCKED)
  SELECT ... , clock_timestamp() AS now FROM trigger_def WHERE id = :id FOR UPDATE [SKIP LOCKED]
  decide under the lock, by source (table below)                      -- may end here: nothing written
  try:
      nested = TransactionTemplate(NESTED)                            -- one JDBC savepoint
      runId = nested.execute(RunCreator.create(workflowName, version, params))
  catch (BadRequestException | NotFoundException | InvalidWorkflowException e):   -- outside the nested boundary
      outcome = FAILED, reason = e.message                            -- savepoint already rolled back
  UPDATE trigger_def SET next_fire_at = ... WHERE id = :id            -- SCHEDULE / CATCH_UP / SKIPPED only
  INSERT INTO trigger_firing (... final values ...)                   -- unique keys are the backstop
COMMIT
```

- **One nested boundary, no `REQUIRED` proxy inside it.** `RunService.create` and `WorkflowService.get` are
  `@Transactional` (`REQUIRED`); calling them inside the savepoint would let a `RuntimeException` crossing their
  proxy mark the outer transaction rollback-only, which would throw away the `FAILED` row and the cursor move. The
  creation logic therefore moves into a plain, non-transactional `RunCreator` (no `@Transactional`, no proxied
  calls; it reads the workflow through the repository / `JdbcTemplate` directly). `RunService.create` keeps its
  `@Transactional` signature and delegates to `RunCreator`, so the existing REST path is unchanged. Inside the
  nested template only `RunCreator` runs; the exception leaves the template (which rolls back to the savepoint) and
  is caught by `TriggerFiring` outside it. The trigger row lock is held throughout: the failure is recorded in the
  same transaction. Any other exception (SQL error, timeout) rolls back the whole unit; nothing is recorded and the
  slot is retried by the next pass.
- **Lock order**: the trigger row is the first lock and no execution transaction ever touches `trigger_def`; run
  creation then inserts new rows only. ADR 0004's order is not involved. A unique violation (impossible while the
  lock is honoured) rolls the whole transaction back, run included, and is counted as `duplicate`.
- **Bounded lock holding**: every statement of a firing transaction ends within `firing-statement-timeout`, and a
  transaction whose client stops sending (a frozen or partitioned former leader) is ended by the server
  `firing-idle-timeout` after its last statement. A trigger row is therefore never held longer than
  `firing-statement-timeout + firing-idle-timeout` (15 s) by a process that stopped. The loop's `SKIP LOCKED`
  retries such a row on every pass. Fire-now and webhooks wait at most `firing-lock-timeout` and then answer `503`
  `unavailable` with `Retry-After: 1`.
- The firing row is inserted once with final values, after the run, so `trigger.fired` (written by its insert)
  carries the `runId` and arrives after the run's own `run.state_changed`.
- Run params: static `params`; webhooks merge the mapped values over them (static < `bodyParam` < `mappings`,
  top-level keys); fire-now merges the request's `params` last. The merged object must fit
  `flowyard.limits.max-input-bytes` (64 KiB serialized): a schedule records `FAILED` (`params too large`);
  fire-now and webhooks answer `413` (nothing recorded).

### Decision under the lock, by source

| Source | Needs `enabled` | Reads / writes `next_fire_at` | Other checks under the lock |
|---|---|---|---|
| `SCHEDULE`, `CATCH_UP`, `SKIPPED` rows (loop) | yes (else nothing) | reads it, moves it | `next_fire_at <= now`, policy table below |
| `MANUAL` (fire-now) | no: fires a paused trigger too | never | `kind` `WEBHOOK` only on an enforced, webhook-enabled deployment (`409` otherwise) |
| `WEBHOOK` | yes (`409` when paused) | - | freshness, credential revision, dedupe, rate limit ([Webhooks](#webhooks)) |

A fire-now that races a due slot serializes on the row: one `MANUAL` row and run, one scheduled row and run, and
exactly one move of `next_fire_at` (by the loop).

### Schedule loop (`triggers`, leader only)

Each pass (interval `poll-interval`, 1 s):

```
now  = SELECT clock_timestamp()
ids  = SELECT id FROM trigger_def WHERE kind = 'CRON' AND enabled AND next_fire_at <= :now
       ORDER BY next_fire_at LIMIT 100
for id in ids, while proceed():
    unit(id)                         # one transaction; repeated for the same id while it is still due,
                                     # at most catchUpLimit + 2 units per trigger per pass
the next pass starts at once (no interval) while the last scan returned 100 ids
```

One unit, under the row lock, with `t = next_fire_at`, `now = clock_timestamp()` read inside the transaction and
the cutoff `c = now - misfire-threshold`. A slot `s` is **missed** iff `s < c`, **due** iff `c <= s <= now`; the same
strict cutoff is used in every count and search below.

| Situation | Action |
|---|---|
| not enabled, `t` null or `t > now` | nothing (another leader already handled it, or it was changed) |
| `t >= c` (due, possibly late) | fire slot `t`, source `SCHEDULE`; `next_fire_at = next(t)` |
| `t < c` (missed): `M` = slots in `[t, c)`, `n = |M|`, `last` = the latest of `M` | by policy, below |
| `SKIP` | one row `SKIPPED`, `scheduled_for = t`, `missed_count = n`, reason `missed`; `next_fire_at = next(c - 1 ns)` (first slot `>= c`) |
| `RUN_ONCE` | fire slot `last`, source `CATCH_UP`, `missed_count = n`; `next_fire_at = next(last)` |
| `RUN_ALL`, `n <= catchUpLimit` | fire slot `t`, source `CATCH_UP`; `next_fire_at = next(t)` (the next unit takes the next slot) |
| `RUN_ALL`, `n > catchUpLimit` | one row `SKIPPED` for the oldest `n - catchUpLimit` slots (`scheduled_for = t`, `missed_count` = their number, reason `catch-up limit`); `next_fire_at` = the oldest kept slot |

- `next(x)` is `CronSchedule.next(x)`: the first slot strictly after instant `x`. `null` (never fires again) sets
  `next_fire_at = NULL`: the trigger stays enabled and idle; the detail shows "no upcoming fire".
- **Finding `M`'s tail without walking all of it.** `SKIP` needs only `t`, `n` and `next(c - 1 ns)`. `RUN_ONCE`
  needs `last`; `RUN_ALL` above the limit needs the newest `catchUpLimit` slots before `c` and the one just before
  them (the last dropped slot, which tells that more exist). Both are found by one search: for `w` = 1 min, 2 min,
  4 min, ... (doubling), walk `next()` from `max(t - 1 ns, c - w)` up to `c`, keeping only a ring buffer of the
  newest `catchUpLimit + 1` slots; stop at the first window whose ring buffer is full or whose start is `t - 1 ns`.
  Walking stops after 1,000,000 `next()` calls per unit in total; a backlog that needs more (only possible with
  second-level schedules missed for months) is handled as `SKIP` with reason `backlog too large`, and a warning is
  logged.
- `n` is counted by walking from `t` and stops at 10,000; a larger backlog stores `missed_count = 10000` (shown as
  "10,000 or more"; for `RUN_ALL` the `SKIPPED` row then stores `10000 - catchUpLimit` as a lower bound, likewise
  labelled).
- `leader_epoch` of the row is the current term's epoch (`0` with `leader.enabled=false`).
- A unit in flight when the term ends commits or rolls back as a whole; the slot is then handled exactly once by
  whichever leader commits first.

### Timing guarantee

A slot is fired as `SCHEDULE` (not missed) when it is processed within `misfire-threshold` of its time. Across a
failover the processing can be delayed by: the handover itself (ADR 0007: at most `session-timeout +
acquire-interval`, 7 s), a former leader that froze while holding the row (at most `firing-statement-timeout +
firing-idle-timeout`, 15 s, during which `SKIP LOCKED` skips it), two poll intervals, and the scan backlog (the
units of other triggers due at the same moment, about one run creation each). Startup refuses
`misfire-threshold < session-timeout + acquire-interval + firing-statement-timeout + firing-idle-timeout +
2 x poll-interval + 10 s` (with defaults: 6 + 1 + 10 + 5 + 2 + 10 = 34 s <= 60 s). The remaining 26 s cover the
backlog of a few hundred simultaneous slots; beyond that a slot can become missed and is then handled by its
policy, never lost silently: `flowyard_trigger_overdue_seconds` shows it, and the history records it.

### Schedule changes (`PUT`, pause, resume)

Each runs in one transaction under the row lock (`FOR UPDATE`, same `lock_timeout`, `503` on timeout) and compares
the stored with the requested state:

| Change | `next_fire_at` |
|---|---|
| create (enabled) | `next(now)` |
| normalized expression or time zone changed | `next(now)`: the new schedule takes effect at the lock boundary |
| `enabled` false -> true (resume, or `PUT` with `enabled: true`) | `next(now)`: paused time is never caught up |
| `enabled` true -> false (pause) | unchanged (the scan ignores disabled rows) |
| anything else (name, description, params, workflow, policy, `catchUpLimit`, webhook settings), resume of an enabled trigger, pause of a paused one | unchanged |

Ordering against a due slot is decided by the lock: if the loop's unit commits first, the slot fires under the old
schedule and the edit then recomputes; if the edit commits first, an old-schedule slot that was due but not yet
fired is not fired (it belongs to a schedule that no longer exists). An edit that does not change the schedule never
drops a due slot. `updated_at` is set only when a stored value actually changes (so a repeated resume emits no
`trigger.changed`).

## Time zones and DST

`CronSchedule` matches the expression against **local wall-clock times** of the trigger's zone
(`CronExpression.next(LocalDateTime)`) and maps each matching wall time to an instant by these rules:

1. **Normal**: the single instant of that wall time.
2. **Overlap** (a wall time that occurs twice, clocks set back): the **earlier** instant (the offset before the
   transition). The second occurrence never fires.
3. **Gap** (a wall time that does not exist, clocks set forward): shifted forward by the length of the gap (the
   `ZonedDateTime.ofLocal` rule: 02:30 in a one-hour gap becomes 03:30 in the new offset).
4. **Collision**: wall times that map to the same instant (a shifted gap time meeting a real one) are one slot.
5. `next(x)` returns the first mapped instant strictly greater than `x`; mapped instants are strictly increasing.

Expected instants (test 1 asserts these literally; Europe/Berlin, 2026: clocks go forward on 29 March at 02:00 CET
to 03:00 CEST and back on 25 October at 03:00 CEST to 02:00 CET):

| Expression | Slots (UTC) |
|---|---|
| `30 2 * * *` around 29 March | `2026-03-28T01:30Z`, `2026-03-29T01:30Z` (02:30 does not exist; shifted to 03:30 CEST), `2026-03-30T00:30Z` |
| `0 * * * *` on 29 March, after 00:00Z | `2026-03-29T01:00Z` (02:00 shifted to 03:00 CEST, collides with the real 03:00: one slot), `2026-03-29T02:00Z` |
| `30 2 * * *` around 25 October | `2026-10-24T00:30Z`, `2026-10-25T00:30Z` (first 02:30, CEST; the second 02:30 CET at 01:30Z does not fire), `2026-10-26T01:30Z` |
| `0 * * * *` on 25 October, from 23:00Z on the 24th | `2026-10-24T23:00Z` (01:00 CEST), `2026-10-25T00:00Z` (02:00 CEST), `2026-10-25T02:00Z` (03:00 CET; the repeated 02:00 CET at 01:00Z does not fire) |

Consequence, documented in `docs/triggers.md`: an hourly schedule has one 2-hour gap per autumn transition, a
daily schedule never fires twice or not at all. Operators who want strict elapsed-time spacing use `UTC`.

## Minimum interval

The check is exact for the expression and independent of the submission time:

1. Expand the time-of-day fields (seconds x minutes x hours) into the sorted set `T` of seconds of the day (at most
   86,400 values).
2. Within a day: the smallest difference of neighbours in `T`.
3. Across midnight: `86400 - max(T) + min(T)`, assuming the next matching day can be the very next day (a lower
   bound; it can only refuse an expression whose matching days are never adjacent, which is accepted as
   conservative).
4. DST gaps: for every gap transition of the zone in the next 100 years (`ZoneRules`, distinct pairs of local
   gap start and gap length `g`), every time `a` of `T` inside the gap is shifted to `a + g`; its distance to the
   next time of `T` after the gap must also meet the bound unless it is zero (a collision, rule 4). Overlaps only
   remove slots and cannot shorten an interval.
5. The smallest of these must be `>= min-cron-interval`; otherwise `400` naming the two wall times that are too
   close (for example `23:59:59 -> 00:00:00 is 1 s`).
6. "Never fires" is `next(now)` returning `null`, the only check that uses the current time (an expression such as
   `0 0 30 2 *` never matches any date).

The same function serves `POST /triggers/preview`, create and update.

## Webhooks

### Request

```
POST /hooks/{triggerId}                      (via the dashboard proxy: /api/hooks/{triggerId})
Content-Type: application/json
X-Flowyard-Timestamp: 1765275330             (unix seconds, decimal, at most 12 digits)
X-Flowyard-Signature: v1=<64 lowercase hex>  (HMAC-SHA256(secret, timestamp + "." + raw body))
```

Several `v1=` values separated by `,` are accepted (the sender may sign with old and new secret during a rotation);
at most 4. The secret is the string shown at creation (`fys_` + 43 base64url characters), used as UTF-8 bytes.

### Availability

Webhooks are enabled only when both hold: operator authentication is enforced (`FLOWYARD_ALLOW_ANONYMOUS` not in
effect) and `FLOWYARD_TRIGGERS_SECRET_KEY` is set. Otherwise: `/hooks/*` answers `404`; creating a `WEBHOOK`
trigger is `400` ("webhook triggers need operator authentication and FLOWYARD_TRIGGERS_SECRET_KEY"); existing
webhook triggers are listed with `webhook.available: false`, and `POST /triggers/{id}/secret` and
`POST /triggers/{id}/fire` on them are `409`. Cron triggers work in every mode (in anonymous mode they grant no more
than the open run route already does).

### Filter chain

| Order | Filter | For `POST /hooks/*` |
|---|---|---|
| `HIGHEST_PRECEDENCE` | `ApiTokenFilter` (only when enforced) | a `POST` whose raw path is exactly `/hooks/<lowercase canonical UUID>` passes without the token; any other verb or spelling below `/hooks` needs the token and then gets `404`/`405` |
| `HIGHEST_PRECEDENCE + 5` | `WebhookIngressFilter` (new; registered in every mode, answers `404` when webhooks are unavailable) | steps 1 to 5 below, then hands the bounded bytes on as a request attribute and a replaying wrapper |
| `HIGHEST_PRECEDENCE + 10` | `RequestSizeFilter` | skips requests carrying the webhook body attribute (already bounded); unchanged for every other route |

The controller verifies the HMAC over, and parses, exactly the bytes the ingress filter read; the body is read once.

### Processing order (nothing is written before the final decision under the lock)

1. **Path and method** (exact raw path, `POST`), else `404`/`405`.
2. **Pre-body throttle, per replica, in memory**: a token bucket per trigger id (`preauth-per-second` 20, burst
   2x) and one global bucket (`preauth-global-per-second` 200); the map holds at most 10,000 ids (least recently
   used evicted). Exceeded: `429`, `Retry-After: 1`, without reading a byte of the body.
3. **Headers**: missing or malformed timestamp or signature: `401`.
4. **Timestamp prefilter** (API clock, only to drop obvious junk cheaply): `|api clock - timestamp| >
   timestamp-tolerance + 60 s` is `401`. The binding check is step 9.
5. **Size**: `Content-Length` above `webhook.max-body-bytes` (64 KiB) is `413` without reading; a chunked body is
   read up to the limit + 1 byte and is `413` when it exceeds it.
6. **Trigger and secret** from a per-replica cache: entry = (kind, enabled, `secret_revision`, decrypted current and
   previous secret, `previous_secret_until`), dropped on `trigger.changed` for that id and after
   `secret-cache-ttl` (5 s). Verification compares every `v1` value in constant time against the current secret
   and the previous one. If none matches and the entry is older than 1 s, the entry is reloaded once and verified
   again (a freshly rotated secret is never refused because of a stale cache; the reload is bounded by step 2).
   Unknown id, a `CRON` trigger, no match, or a secret that cannot be decrypted (`key_mismatch`): all `401` with
   the same body.
7. **Body**: empty body is JSON `null`; otherwise `Content-Type` must be `application/json` or `*/*+json` (`415`),
   must parse (`400`), must not contain U+0000 (`400`).
8. **Dedupe key** = `SHA-256("v1" || 0x00 || timestamp || "." || raw body)`: the signed bytes, independent of the
   secret that signed them. Old-only, new-only and dual-signed copies of one delivery have one key.
9. **Firing transaction, final decision under the row lock** (all with `now = clock_timestamp()`):
   - a firing with this dedupe key exists: `200`, its stored result, `duplicate: true`, no new run (checked first, so
     a retry of an accepted delivery is answered even after the window or a rotation);
   - `|now - timestamp| > timestamp-tolerance`: `401` (`stale`). The database clock decides, so every replica
     agrees regardless of its own clock;
   - credential: if the locked row's `secret_revision` differs from the revision the request was verified against,
     the secrets of the locked row are decrypted and the MACs verified again (`401` if none matches). If the only
     matching secret is the previous one, `previous_secret_until > now` is required (`401` otherwise). A request
     that waited for the lock across a rotation or an expiry is therefore judged by the state at its commit;
   - trigger paused: `409` `conflict`;
   - firings of this trigger with `fired_at > now - 1 min`, sources `SCHEDULE`, `CATCH_UP`, `WEBHOOK` (not
     `MANUAL`), `>= rate_limit_per_minute`: `429` with `Retry-After` (seconds until the oldest leaves the window).
     Cluster-wide, because it is read under the row lock;
   - otherwise map the payload and create the run: `202` with outcome `STARTED`, or `202` with `FAILED` and the
     reason (recorded; retrying will not help, so a 2xx stops the sender's retries).

Replay protection follows from steps 8 and 9: a captured request is accepted only within the window, and then only
as a duplicate of itself; pruning keeps every receipt for longer than the window ([Housekeeping](#housekeeping)). A
sender that wants two runs of an identical body uses two different timestamps or a nonce in the body.

Rejected requests write no row; they are counted (`flowyard_webhook_requests_total{result}`) and logged at `WARN` at
most once per minute per replica with count, trigger id and client address, never headers or body (as
`ApiTokenFilter`).

### Proxy

nginx normalizes the URI before `location` matching and `proxy_pass`, so the API cannot see the client's spelling
through the proxy. The web image gets a dedicated block that checks the raw request line:

```nginx
location ^~ /api/hooks/ {
    if ($request_uri !~ "^/api/hooks/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})$") { return 404; }
    limit_except POST { deny all; }
    client_max_body_size 64k;                               # = webhook.max-body-bytes
    proxy_pass http://flowyard_api/hooks/$1;                # forwards the checked id only
    proxy_connect_timeout 500ms;
    proxy_next_upstream error timeout;                      # a POST that reached a replica is never re-sent
    proxy_http_version 1.1;
    proxy_set_header Connection "";
    proxy_set_header Host $host;
    proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
}
```

(The capture is taken in the `if` and is used by `proxy_pass`; if the pinned nginx does not keep `$1` across the
`if`, a `map $request_uri $flowyard_hook_id` gives the same result.) The exact-path contract tests run both
directly against the API and through the proxy.

### Payload mapping

- `bodyParam` (default `"payload"`, `null` to omit): the whole parsed body is put under this key.
- `mappings`: `{"<param>": "<JSON Pointer>"}`, at most 50 entries, param names as `bodyParam`, pointers per
  RFC 6901 (at most 500 characters). A pointer that does not resolve sets the param to `null`.
- Merge: static `params` < `bodyParam` < `mappings` (top-level keys). Every handler receives the run `params` as
  today; nothing else changes in execution.

### Secrets

- Generated with `SecureRandom`: 32 bytes, `fys_` + base64url without padding. Returned only by `POST /triggers`
  (kind `WEBHOOK`) and `POST /triggers/{id}/secret`; never by `GET`, never logged, never in events.
- **Wrapping key**: `FLOWYARD_TRIGGERS_SECRET_KEY`, base64 of exactly 32 random bytes
  (`openssl rand -base64 32`); startup refuses any other length, and refuses a value equal to an example from the
  documentation. The operator token is never used (the compose default token is public, and a database copy would
  expose every secret). Key id = first 8 bytes of `HMAC-SHA256(key, "flowyard-webhook-key-id")`, stored next to each
  ciphertext.
- Stored as AES-256-GCM: 12-byte random nonce, associated data = trigger id || revision, so a ciphertext copied to
  another row or revision does not decrypt.
- **Rotation of a webhook secret**: the new secret replaces the current one, `secret_revision` + 1; the old one moves
  to `previous_secret_enc` valid for `secret-rotation-grace` (24 h); a second rotation within the grace drops the
  older one. If the current ciphertext cannot be decrypted (unknown key id), rotation is a **recovery rotation**: the
  unreadable ciphertext is discarded, no previous secret is kept, and the response says
  `previousSecretValidUntil: null`.
- **Key rotation**: set `FLOWYARD_TRIGGERS_SECRET_KEY` to the new key and `FLOWYARD_TRIGGERS_SECRET_KEY_PREVIOUS` to
  the old one on every replica. Decryption picks the key by key id. The leader's `trigger-history` loop re-wraps
  every ciphertext under an old key id with the current key (one trigger per transaction, under its row lock,
  revision unchanged); `flowyard_trigger_secrets_stale` counts what is left; when it is 0 the previous key can be
  removed. A ciphertext under a key that is in neither setting is unreadable: those webhooks answer `401`
  (`key_mismatch`), are shown with `webhook.secretReadable: false`, and need a recovery rotation. The API logs their
  number at startup.

## Housekeeping

A second leader-only loop `trigger-history` (every `history-cleanup-interval`, 10 min) does two things, checking
`proceed` between batches:

- **Pruning.** Rows with `fired_at >= now - protected-window` are never deleted, where `protected-window =
  2 x timestamp-tolerance + 1 min` (11 min: the window in which a signed request can still be presented, with its
  dedupe receipt, and the one-minute rate window, both with margin). Older rows are deleted when they are older than
  `history-retention` (30 d) or beyond the newest `history-max-per-trigger` (1,000) of their trigger. A busy webhook
  may therefore hold more than 1,000 rows for a few minutes (at most `rate_limit_per_minute x 11` plus manual
  firings). Batches of 1,000 rows per transaction. Deleting history never affects runs. Startup refuses
  `history-retention < protected-window`.
- **Re-wrapping** secrets under an old key id (see [Secrets](#secrets)).

Overlap is harmless (deletes of the same rows; re-wrap under the row lock).

## Event routing

Today `Subscription.matches` sends every event without `runId` to every stream, run-filtered ones included. With
trigger events that would put unrelated trigger traffic on run-detail streams. The matcher becomes a rule by event
name:

- unfiltered stream: every event;
- stream filtered on run `R`: events whose `runId` is `R`, plus the **broadcast** events `stream.resync`,
  `chaos.injected` and `leader.changed` (a fixed set in `EventHub`; unchanged behaviour for them). Every other event
  without `runId` (`trigger.changed`, `trigger.fired` without a run) is not sent to filtered streams.

`trigger.fired` with a `runId` therefore reaches the stream filtered on that run, after its `run.state_changed`.

## Observability

| Metric | Type | Meaning |
|---|---|---|
| `flowyard_trigger_firings_total{kind,source,outcome}` | counter | Firing rows committed by this replica. |
| `flowyard_trigger_missed_slots_total{policy}` | counter | Slots found missed (sum of `missed_count`). |
| `flowyard_trigger_fire_delay_seconds` | histogram | `fired_at - scheduled_for` of `SCHEDULE` rows; buckets 0.05 to 60 s. |
| `flowyard_trigger_overdue_seconds` | gauge, leader only | `max(now - next_fire_at)` over enabled cron triggers, 0 when none is due; refreshed each pass. |
| `flowyard_triggers{kind,state}` | gauge, leader only | Triggers by kind and `enabled`/`paused`; registered per term like the database gauges (ADR 0007). |
| `flowyard_trigger_secrets_stale` | gauge, leader only | Webhook ciphertexts under a key id other than the current key's. |
| `flowyard_webhook_requests_total{result}` | counter | `accepted`, `failed`, `duplicate`, `unauthorized`, `key_mismatch`, `stale`, `too_large`, `bad_request`, `unsupported_media_type`, `paused`, `rate_limited`, `throttled`, `busy` (lock timeout). |

`flowyard_leader_loop_last_pass_timestamp_seconds{loop}` gains `triggers` and `trigger-history`. Grafana, new row
"Triggers": firings per minute by outcome, `histogram_quantile(0.99, ...fire_delay...)`, overdue seconds,
webhook requests by result. Alert suggestion: `max(flowyard_trigger_overdue_seconds) > 120` for 2 min.

## Configuration

| Property (`flowyard.triggers.*`) | Environment | Default |
|---|---|---|
| `enabled` | `FLOWYARD_TRIGGERS_ENABLED` | true |
| `poll-interval` | `FLOWYARD_TRIGGERS_POLL_INTERVAL` | 1s |
| `misfire-threshold` | `FLOWYARD_TRIGGERS_MISFIRE_THRESHOLD` | 60s |
| `min-cron-interval` | `FLOWYARD_TRIGGERS_MIN_CRON_INTERVAL` | 10s |
| `firing-statement-timeout` | - | 10s |
| `firing-idle-timeout` | - | 5s |
| `firing-lock-timeout` | - | 2s |
| `max-triggers` | - | 1000 |
| `history-retention` | `FLOWYARD_TRIGGERS_HISTORY_RETENTION` | 30d |
| `history-max-per-trigger` | - | 1000 |
| `history-cleanup-interval` | - | 10m |
| `secret-key` | `FLOWYARD_TRIGGERS_SECRET_KEY` | unset: webhooks disabled |
| `secret-key-previous` | `FLOWYARD_TRIGGERS_SECRET_KEY_PREVIOUS` | unset |
| `webhook.max-body-bytes` | `FLOWYARD_TRIGGERS_WEBHOOK_MAX_BODY_BYTES` | 65536 |
| `webhook.timestamp-tolerance` | - | 5m |
| `webhook.default-rate-limit-per-minute` | - | 60 |
| `webhook.preauth-per-second` / `webhook.preauth-global-per-second` | - | 20 / 200 |
| `webhook.secret-rotation-grace` | - | 24h |
| `webhook.secret-cache-ttl` | - | 5s |

Startup refuses: `poll-interval < 200ms`; the `misfire-threshold` bound of [Timing guarantee](#timing-guarantee);
`min-cron-interval < 1s`; `firing-idle-timeout < 1s`; `firing-lock-timeout >= firing-statement-timeout`;
`history-retention < 2 x timestamp-tolerance + 1 min`; `webhook.max-body-bytes > flowyard.limits.max-body-bytes`; a
secret key (current or previous) that is not 32 bytes of base64 or equals a documented example. With
`enabled=false` there is no loop, `/triggers*` and `/hooks/*` answer `404`, and existing rows are kept. The compose
file passes `FLOWYARD_TRIGGERS_SECRET_KEY` through from the environment with an empty default (webhooks off until an
operator sets one); the end-to-end setup generates a random key.

## Contract

Additive. All `/triggers` routes need the operator token; `/hooks/{id}` does not (and exists only when webhooks are
available). Errors are problem+json with the existing types. Timestamps ISO-8601 UTC with milliseconds. The
dashboard reaches everything under `/api`.

### Trigger object

```json
{"id": "3b9e2f4a-6c1d-4e8f-9a7b-0c5d1e2f3a4b",
 "name": "nightly-etl",
 "kind": "CRON",
 "enabled": true,
 "description": "Load yesterday's orders",
 "workflow": {"name": "etl", "version": null},
 "params": {"region": "eu"},
 "cron": {"expression": "0 2 * * *", "normalized": "0 0 2 * * *", "timezone": "Europe/Istanbul",
          "missedRunPolicy": "RUN_ONCE", "catchUpLimit": 10, "nextFireAt": "2026-12-10T23:00:00.000Z"},
 "webhook": null,
 "lastFiring": {"id": 812, "source": "SCHEDULE", "scheduledFor": "2026-12-09T23:00:00.000Z",
                "firedAt": "2026-12-09T23:00:00.412Z", "outcome": "STARTED", "reason": null,
                "runId": "6f0c...", "missedCount": null, "leaderEpoch": 7},
 "createdAt": "2026-12-01T09:00:00.000Z",
 "updatedAt": "2026-12-01T09:00:00.000Z"}
```

A webhook trigger has `"cron": null` and:

```json
"webhook": {"path": "/hooks/3b9e2f4a-6c1d-4e8f-9a7b-0c5d1e2f3a4b", "available": true, "secretReadable": true,
            "bodyParam": "payload", "mappings": {"ref": "/ref", "sha": "/head_commit/id"},
            "rateLimitPerMinute": 60, "secretHint": "x9Qa", "secretRevision": 2, "secretRotatedAt": "...",
            "previousSecretValidUntil": null}
```

- `workflow.version` `null`: the latest version at fire time. `cron.expression` is stored as entered for display;
  `normalized` is the 6-field form actually used. `cron.nextFireAt` `null`: the expression never fires again (a
  paused trigger keeps its last value; resuming recomputes it).
- `GET /triggers/{id}` adds `"upcoming": ["...", "..."]` (next 5 slots from now; empty for webhooks and for paused
  triggers) to the object. `lastFiring` is `null` before the first firing.

### Firing object

```json
{"id": 813, "triggerId": "3b9e...", "source": "CATCH_UP", "scheduledFor": "2026-12-08T23:00:00.000Z",
 "firedAt": "2026-12-09T00:12:07.031Z", "outcome": "STARTED", "reason": null, "runId": "a7d1...",
 "missedCount": 3, "missedCountCapped": false, "leaderEpoch": 7}
```

`source`: `SCHEDULE | CATCH_UP | MANUAL | WEBHOOK`; `outcome`: `STARTED | SKIPPED | FAILED`; `reason`: `null` for
`STARTED`; `missed`, `catch-up limit` or `backlog too large` for `SKIPPED`; the run creation error for `FAILED` (for
example `workflow 'etl' not found`, `params too large`). `scheduledFor` only for cron rows; `leaderEpoch` only for
`SCHEDULE`/`CATCH_UP`/scheduled `SKIPPED` rows, else `null`; `missedCountCapped` is `true` when the count stopped
at its cap ("or more").

### Endpoints

| Endpoint | Request | Response |
|---|---|---|
| `GET /triggers?kind=&workflow=` | - | `200` `{"items": [Trigger...], "webhooksAvailable": true}` sorted by name, without `upcoming`; at most `max-triggers`; `webhooksAvailable` is true only when operator authentication is enforced and `FLOWYARD_TRIGGERS_SECRET_KEY` is set |
| `POST /triggers` | Trigger input (below) | `201` Trigger, `Location: /triggers/{id}`; a `WEBHOOK` adds `"secret": "fys_..."` (only here) |
| `GET /triggers/{id}` | - | `200` Trigger with `upcoming` |
| `PUT /triggers/{id}` | Trigger input; `kind` must equal the stored kind (`400`) | `200` Trigger; `nextFireAt` per [Schedule changes](#schedule-changes-put-pause-resume) |
| `DELETE /triggers/{id}` | - | `204`; history is deleted with it, runs stay |
| `POST /triggers/{id}/pause` | - | `200` Trigger (idempotent, no event when already paused) |
| `POST /triggers/{id}/resume` | - | `200` Trigger (idempotent; `nextFireAt` recomputed only on a real false -> true) |
| `POST /triggers/{id}/fire` | optional `{"params": {...}}` | `201` `{"firing": Firing, "run": {"id": "...", "state": "RUNNING"}}`; `run` `null` and firing `FAILED` when run creation failed; works while paused; `409` for a webhook trigger when webhooks are unavailable; `503` on lock timeout |
| `POST /triggers/{id}/secret` | - | `200` `{"secret": "fys_...", "secretHint": "x9Qa", "secretRevision": 3, "previousSecretValidUntil": "..." or null}`; `409` for a `CRON` trigger or when webhooks are unavailable |
| `GET /triggers/{id}/firings?beforeId=&limit=50` | - | `200` `{"items": [Firing...], "nextBeforeId": 762}` newest first, `limit` at most 200, `nextBeforeId` `null` at the end |
| `POST /triggers/preview` | `{"expression": "0 2 * * *", "timezone": "Europe/Istanbul", "count": 5}` | `200` `{"normalized": "0 0 2 * * *", "minIntervalSeconds": 86400, "nextFireTimes": ["..."]}`; `400` with the parse or interval error; `count` 1 to 20 |
| `POST /hooks/{triggerId}` | signed JSON body, see [Webhooks](#webhooks) | `202` / `200` WebhookResult; `400 401 404 409 413 415 429 503` |

Trigger input:

```json
{"name": "nightly-etl", "kind": "CRON", "enabled": true, "description": null,
 "workflow": {"name": "etl", "version": null}, "params": {"region": "eu"},
 "cron": {"expression": "0 2 * * *", "timezone": "Europe/Istanbul", "missedRunPolicy": "RUN_ONCE",
          "catchUpLimit": 10}}
```

```json
{"name": "on-push", "kind": "WEBHOOK", "workflow": {"name": "build"}, "params": {},
 "webhook": {"bodyParam": "payload", "mappings": {"ref": "/ref"}, "rateLimitPerMinute": 60}}
```

Validation (`400` `bad-request` naming the field): name pattern and unique (`409` `conflict` when taken);
`kind` `CRON` needs `cron` and no `webhook`, and vice versa; `WEBHOOK` only when webhooks are available; the
workflow (and pinned version) must exist now; `params` an object without U+0000 within `max-input-bytes`;
`expression` parses, passes [Minimum interval](#minimum-interval) and fires at least once; `timezone` a valid
region-based IANA id (`ZoneId.of`; fixed offsets only as `UTC`); `catchUpLimit` 1 to 100 (default 10),
`missedRunPolicy` default `RUN_ONCE`; `rateLimitPerMinute` 1 to 600 (default from config); mappings as above; at
most `max-triggers` triggers (`409`). Unknown fields are refused. `enabled` defaults to `true`; in `PUT` it behaves
as pause/resume. `404` `not-found` for an unknown id on every `{id}` route.

WebhookResult:

```json
{"triggerId": "3b9e...", "firingId": 905, "outcome": "STARTED", "runId": "c2e4...", "reason": null,
 "duplicate": false}
```

### `GET /runs/{id}` (additive field)

`"trigger": {"id": "3b9e...", "name": "nightly-etl", "kind": "CRON", "firingId": 812, "source": "SCHEDULE",
"scheduledFor": "..."}` for a run started by a trigger, otherwise `null` (read through the unique `run_id` of
`trigger_firing`; `null` again once the history row is pruned). `GET /runs` gains a filter `trigger={id}`.

### Events

```
event: trigger.fired
data: {"triggerId":"3b9e...","triggerName":"nightly-etl","kind":"CRON","firingId":812,"source":"SCHEDULE",
       "scheduledFor":"2026-12-09T23:00:00.000Z","outcome":"STARTED","reason":null,"runId":"6f0c...",
       "missedCount":null,"missedCountCapped":false,"leaderEpoch":7,
       "nextFireAt":"2026-12-10T23:00:00.000Z","ts":"2026-12-09T23:00:00.412Z"}

event: trigger.changed
data: {"triggerId":"3b9e...","name":"nightly-etl","kind":"CRON","change":"paused","enabled":false,
       "nextFireAt":"2026-12-10T23:00:00.000Z","ts":"2026-12-09T10:15:30.123Z"}
```

- `trigger.fired` carries every field of the Firing object (`firingId` for `id`) plus `triggerName`, `kind` and
  `nextFireAt`, so a client can add the history row without a refetch. `ts` is the row's `fired_at`.
- `trigger.changed.ts` is `updated_at` (`clock_timestamp()` for `deleted`). `change`: `created | updated | paused |
  resumed | deleted | secret_rotated`. No secret material in either event.
- Routing per [Event routing](#event-routing). Clients ignore event names they do not know (already true).

### Dashboard behaviour

- **Navigation**: a "Triggers" entry; routes `/triggers`, `/triggers/new`, `/triggers/:id`, `/triggers/:id/edit`.
  Trigger screens use the unfiltered stream.
- **Triggers list**: one row per trigger: name, kind, target workflow (and pinned version), schedule in words and
  the raw expression with its time zone (cron) or "Webhook" (with "unavailable" when `webhook.available` is false,
  and a warning when `secretReadable` is false), enabled state with a pause/resume toggle, next fire time (relative
  and absolute, in the trigger's zone and the browser's), last firing outcome with a link to its run. Filter by
  kind and workflow. Updates live on `trigger.changed` (refetch the list) and `trigger.fired` (update that row's
  `lastFiring` and `nextFireAt` in place). The empty state explains both kinds and links to "New trigger"; when
  webhooks are unavailable it says why (no secret key or anonymous mode).
- **Trigger detail**: the settings; for cron the next 5 fire times (`upcoming`), the minimum interval, and the
  missed-run policy in plain words ("After downtime: run once for the latest missed time"); for webhooks the full
  URL (origin + `/api` + `path`), the secret hint and revision, a "Rotate secret" action (confirm, then show the new
  secret once with copy and a warning that it will not be shown again, and the previous one's expiry or "no grace:
  the previous secret was unreadable"), and a signing example (shell with `openssl`, and Node). Actions: Fire now
  (optional params JSON editor; also offered while paused, labelled as such; on success link to the run),
  Pause/Resume, Edit, Delete (confirm by typing the name). History table: fired at, source, scheduled for, outcome
  with reason, missed count ("3 missed", "10,000 or more"), leader epoch on hover, run link with the run's live
  state; newest first, "Load more" through `nextBeforeId`; new rows prepended from `trigger.fired` for this trigger
  (no refetch). A `trigger.changed` with `deleted` for the open trigger shows "This trigger was deleted" and links
  back.
- **Create/edit form**: kind chosen first (fixed when editing; `WEBHOOK` disabled with an explanation when
  unavailable); name; workflow picker from `GET /workflows` with "latest" or a version; params JSON editor validated
  as an object. Cron: expression field with live preview through `POST /triggers/preview` (debounced, 300 ms;
  shows the normalized form, minimum interval and next 5 times, or the error), time zone picker (default the
  browser's zone; `UTC` offered first; a note on DST rules for zones with transitions), missed-run policy as three
  explained options, catch-up limit only for `RUN_ALL`. Editing shows which changes reset the next fire time
  (expression, time zone). Webhook: body param, mappings as key/pointer rows, rate limit. Server `400` field
  errors are shown at the field. After creating a webhook the secret is shown once in a dialog that must be
  acknowledged before leaving.
- **Run detail**: when `trigger` is not `null`, a "Started by" line with the trigger name (link), source and
  scheduled time.
- Event names `trigger.fired` and `trigger.changed` are added to the client's `EVENT_NAMES` and parsers.

## Tests that must exist

Against a real PostgreSQL 16; the clock of the planner is injectable; loops and services are plain objects that
can be created twice on one database (two "replicas"), as in ADR 0007.

1. `CronSchedule`: 5- and 6-field expressions, macros, normalization, invalid expressions, "never fires"; the DST
   table of [Time zones and DST](#time-zones-and-dst) asserted literally; preview, the loop and catch-up produce the
   same instants (one enumerator).
2. Minimum interval: refused at 9 s and accepted at 10 s; `59 59 23 * * *` with `0 0 0 * * *` (as one expression,
   `0,59 0,59 0,23 * * *`) refused regardless of the submission time (run with two fake "now" values); a gap shift
   that brings two times closer than the bound refused in `Europe/Berlin` and accepted in `UTC`; error names the
   two wall times.
3. Slot planner (unit, fake clock): every row of the unit table with the strict cutoff (a slot exactly at `c` is
   due); `RUN_ALL` over the limit; an irregular second-level schedule with a backlog above 10,000 slots and
   `catchUpLimit` 100: the kept 100 slots, the summary row and the cursor are exactly those of a brute-force
   enumeration; the 1,000,000-step fallback; `next()` returning `null`.
4. `TriggerScheduleIT`: a trigger every 10 s fires on time for 3 slots; each slot one row and one run;
   `fire_delay` below 2 s; `trigger.fired` after `run.state_changed` of that run.
5. Missed policies: `next_fire_at` set 1 h into the past (simulated downtime) for `SKIP`, `RUN_ONCE`, `RUN_ALL`
   with limits above and below the backlog: exact rows, `missed_count`s, runs and the new `next_fire_at`; a slot
   45 s late fires as `SCHEDULE`.
6. Overlap: two loops (forced leaders) on one database, 20 triggers with due slots, concurrent passes repeated
   50 times: exactly one row and one run per slot, no deadlock; with the row lock bypassed by a test hook, the
   unique constraint still leaves one run per slot (the loser rolled back, no orphan run or tasks).
7. Guard and timeouts: a term that ends during a pass stops before the next unit; a standby does not fire; a
   firing transaction paused by a test hook after it locked the row is ended by the server within
   `firing-idle-timeout`, and a second loop then fires the slot as `SCHEDULE`.
8. Run creation failures inside the savepoint: missing workflow, missing pinned version, params too large, run
   limits: exactly one committed `FAILED` row, no run, no tasks, `next_fire_at` moved, the trigger lock held until
   commit (a concurrent fire-now waits); the outer transaction is not rollback-only (asserted directly).
9. Fire-now: on a paused cron trigger it fires and leaves `next_fire_at` untouched; raced 50 times with a due slot:
   one `MANUAL` run, one scheduled run, one cursor move each time.
10. Schedule changes: rename, params edit, policy edit and a repeated resume do not move `next_fire_at` and do not
    drop a due slot; an expression change recomputes; both orderings of an expression change against a due slot
    (edit first: old slot not fired; unit first: old slot fired, then recompute); paused time not caught up;
    `trigger.changed` per real change only; a firing never emits `trigger.changed`.
11. `WebhookIT`: valid signature -> `202` and a run with mapped params (static < body < mappings, missing pointer ->
    `null`); wrong signature, unknown id, cron trigger id, stale and future timestamps (by database clock, with the
    API clock skewed by a test clock), malformed headers -> identical `401` and no row; replay -> `200`
    `duplicate` with the first result and one run; the same body with a new timestamp -> a second run; during a
    rotation an old-only, a new-only and a dual-signed copy of one delivery return the same firing id; the previous
    secret after the grace -> `401`; `413` for a declared length and for a chunked body (at most 64 KiB + 1 byte
    read, asserted on the wrapped stream); throttle `429` before any body byte is read; `415`; NUL `400`; paused
    `409`; lock timeout `503`.
12. Acceptance under the lock: two webhook services (replicas) on one database; a request verified with revision
    R waits on the row lock while the other replica rotates twice (R+2): refused; a request that waits past its
    timestamp window: refused as `stale`; a request signed with a secret issued one second earlier on the other
    replica is accepted (cache reload).
13. Rate limits: cluster-wide limit with two webhook services under concurrent requests: accepted firings in a
    minute never exceed the limit, `Retry-After` present; manual firings do not count; the pre-body throttle answers
    without any statement (statement counter on the data source).
14. Path and filter order: only `POST` on the exact lowercase path is open (upper-case UUID, trailing slash, `GET`,
    `%2F`, `;` parameters, dot segments need the token or get `404`), run directly against the API **and** through
    the nginx image; the filter order of the table is asserted from the registered filter beans.
15. Availability: anonymous mode without and with a secret key: webhook creation `400`, `/hooks/*` `404`, secret
    rotation and fire-now on an existing webhook trigger `409`; enforced mode without a key: the same; with a key:
    enabled.
16. Secrets: never in `GET` or events (golden check that no field contains `fys_`); ciphertext bound to trigger id
    and revision; key rotation with `secret-key-previous`: webhooks keep working, the re-wrap empties
    `flowyard_trigger_secrets_stale`; an unknown key: `401` `key_mismatch`, `secretReadable: false`, a recovery
    rotation returns `previousSecretValidUntil: null`; startup refuses short keys and documented example keys.
17. History pruning: with `history-max-per-trigger` 10 and 600 webhook firings in a minute, a cleanup pass deletes
    nothing inside the protected window: a replay of the oldest accepted request still answers `duplicate`, and
    the rate limit still counts every firing of the last minute; older rows are pruned by retention and cap; runs
    untouched.
18. Event routing: a stream filtered on run R receives `trigger.fired` of R, not `trigger.changed` nor
    `trigger.fired` of other runs or without a run, and still receives `stream.resync`, `chaos.injected` and
    `leader.changed`; golden payloads of `trigger.fired` (with `leaderEpoch`) and `trigger.changed` in
    `EventContractIT`; no `pg_notify` in the schema (ADR 0005 test).
19. API contract: CRUD, validation messages per field, `409` on duplicate name and on `max-triggers`, preview,
    firings paging, `GET /runs/{id}.trigger`, `GET /runs?trigger=`; startup validation of every refused
    configuration.
20. `TriggerFailoverContainerIT` (tag `container`, two API containers as in `LeaderFailoverContainerIT`, test
    `min-cron-interval` 2 s, a trigger every 2 s): SIGKILL the leader between slots; then `docker pause` the leader
    **after** it has locked a trigger row (a test hook holds the unit after the lock); afterwards every slot in the
    window has exactly one row and none is `SKIPPED` or `CATCH_UP` (the bound of [Timing
    guarantee](#timing-guarantee) holds); after unpausing, the paused replica's transaction is gone and it fires
    nothing; a webhook sent through each replica in turn yields one run per distinct request.
21. Web unit tests: event parsing of both events, list/detail store updates on events (history row built from the
    event alone), form validation and preview handling, secret dialog shown once, unavailable-webhook states.
22. Playwright `web/e2e/triggers.spec.ts` against the compose stack with a generated secret key: create a webhook
    trigger in the form, read the secret from the dialog, sign and send a request from the test (Node `crypto`)
    through the proxy, see the firing appear in the history live and its run reach `SUCCEEDED`; a second identical
    request shows no new row; a non-canonical path through the proxy is `404`; Fire now on a paused cron trigger;
    pause and see the list update.

Checked by mutation during implementation: removing the unique constraints makes the bypass case of test 6 fail;
a dedupe key over the MAC instead of the signed bytes fails test 11 (rotation); `RunService.create` called inside
the savepoint fails test 8 (rollback-only); recomputing `next_fire_at` on every `PUT` fails test 10; count-only
pruning fails test 17; a rate limit counted in memory fails test 13; firing on standbys fails test 7.

## Invariants kept

- ADR 0004: lock order untouched; `trigger_def` is locked first and only by trigger transactions; run creation
  is the existing logic, moved into `RunCreator` without change of behaviour.
- ADR 0005: both events are outbox rows from database triggers in the changing transaction; no `NOTIFY`. The
  routing change keeps every existing event's delivery as it is.
- ADR 0007: firing is a leader task with per-unit term checks; correctness under overlap comes from the row lock
  and unique constraints; the webhook rate limit and the final acceptance are decided in the database; per-replica
  state (secret cache, pre-body throttle) is only an optimisation and a coarse guard.

## Consequences

- Runs can start without an operator: a schedule starts within about 1 s of its time, and within the timing bound
  across a failover; after longer downtime the policy decides, and the history shows what was skipped.
- A second, narrow credential exists per webhook. Its compromise starts runs of one workflow with chosen params
  (bounded by the rate limit) and nothing else. Unauthenticated requests cost at most an in-memory check and a
  cached lookup, and never more than 64 KiB read.
- Webhooks require a dedicated key; the one-command demo has them off until `FLOWYARD_TRIGGERS_SECRET_KEY` is set.
  Losing the key means rotating every webhook secret (recovery rotation).
- Firing transactions are bounded by their timeouts; a very large workflow whose run creation statement exceeds
  `firing-statement-timeout` cannot be triggered until the timeout is raised (recorded as a failed unit, logged).
- Each trigger fire is one more short transaction on the leader; 1,000 triggers due in the same second fire within
  a few seconds (100 per scan, scans back to back while work remains).
- README (modules list), `api.md` (triggers, hooks, events, the open route, event routing), `deployment.md`
  (secret key and its rotation, proxy path for webhooks), `observability.md`, `execution-model.md` (who starts
  runs) are updated with the implementation; a new `docs/triggers.md` explains cron syntax, DST rules, policies and
  webhook signing with examples.

## Alternatives considered

- **Every replica fires, the unique constraint decides**: correct, but N transactions per slot and losers
  creating and rolling back runs. Leader-only plus the constraint is cheaper and observable.
- **A queue of precomputed slots** (insert the next N slots as rows): makes "missed" explicit but needs
  regeneration on every edit and time zone change; computing from `next_fire_at` is one column.
- **pg_cron**: an extension, a database-side schedule outside the engine's history, metrics and leader model.
- **Operator token or per-trigger bearer token for webhooks**: the token grants everything; a bearer token is
  replayable forever by anyone who sees one request. HMAC with a timestamp binds each request to its body and time.
- **Storing the secret as a hash**: impossible, HMAC verification needs the secret itself.
- **Wrapping key derived from the operator token**: no extra setting, but the compose default token is public and
  a token rotation would silently break every webhook. Rejected.
- **Dedupe key from the MAC or a delivery-id header**: the MAC differs per secret (two runs during a rotation); an
  unsigned header can be changed by a replaying attacker. The hash of the signed bytes has neither problem.
- **A second transaction to record a failed run creation**: releases the trigger lock between decision and record.
  Replaced by the nested savepoint with `RunCreator`.
- **Spring's own DST handling and sampling of 50 slots for the minimum interval**: behaviour not specified by us
  and a check that depends on the submission time. Replaced by the explicit rules and the exact analysis.
- **Overlap policy** (skip a slot while the previous run of the trigger is still running) and **internal event
  triggers** (start a run when another run finishes): useful, not part of this ADR; the firing transaction is the
  place to add both later.

## Open points to check at implementation

- That `CronExpression.next(LocalDateTime)` matches wall times without any zone logic of its own (expected: it
  works on any `Temporal`); `CronSchedule` then applies the DST rules itself.
- That `SET LOCAL idle_in_transaction_session_timeout` takes effect for the rest of the transaction on PostgreSQL 16
  (expected; otherwise set it on the connection checkout and reset it on return).
- The nginx `if` capture in the hook location on the pinned image (fallback: `map`).
- Whether `GET /runs?trigger=` needs an index beyond the unique `run_id` (it joins from the firing side; expected
  fine at 1,000 rows per trigger).

## Deviations recorded at implementation

- `GET /triggers` also returns `webhooksAvailable` (contract addition requested by the dashboard; see Endpoints).
- `trigger_firing.missed_count_capped boolean` (V13): the "or more" flag of `missedCountCapped` is stored instead of
  being derived from the count and the current `catchUpLimit`, which can change later.
- `trigger_def.cron_expression` stores the expression as entered; the normalized 6-field form is derived on read
  (normalization is deterministic), so `cron.expression` can be shown as entered.
- A `SKIPPED` row written by the schedule loop has source `CATCH_UP`; a `RUN_ALL` catch-up run has `missed_count` 1.
- Webhook secrets get revision 1 at creation; the previous secret keeps the ciphertext of revision - 1 (its AAD).
- The final credential check under the lock always re-verifies against the locked row's secrets (not only when the
  revision differs); same outcome, one decryption more.
- `POST`/`PUT`/pause/resume answer the Trigger object without `upcoming`; only `GET /triggers/{id}` adds it.
- The nginx hook location uses the `map $request_uri` fallback named in the ADR (with `$request_uri` and the query
  string, so a query string is refused too) and returns nginx's own 404.
- Test hook for test 20: `flowyard.triggers.testing.hold-after-lock` (unset in every deployment) holds the first
  scheduled unit of a trigger named `hold-*` once per process.
- The secret cache is also invalidated on `trigger.changed` seen by the replica's event hub, which only reads the
  outbox while streams are open; otherwise the 5 s TTL and the reload-on-mismatch apply, as specified.
- After review: under the lock the credential is verified before the receipt lookup (a known delivery's result is
  disclosed only to a currently valid secret; a retry signed with a secret past its grace gets `401`); an unreadable
  current secret is `key_mismatch` even when the previous one decrypts; signatures are compared against every
  candidate before deciding.
- After review: a signature mismatch reloads the cache entry once at any age (coalesced with a concurrent reload;
  the pre-body throttle bounds it), instead of only entries older than 1 s.
- After review: a loop pass pages through the due set by `(next_fire_at, id)` and yields after a time budget
  (5 poll intervals, at least 5 s); the remainder is the next pass's work.
- After review: freshness under the lock is compared in milliseconds; the minimum-interval analysis works in elapsed
  time across each DST gap; firing timeouts are validated in the whole milliseconds sent to PostgreSQL; documented
  example keys are compared as bytes; `flowyard_trigger_secrets_stale` is NaN until the term's first count; a
  whitespace-only webhook body is `400`.
