# Fair scheduling

Without scheduling, every worker claims the oldest `READY` task of the whole queue. A run that makes 20,000 tasks
ready at once then goes ahead of everything that becomes ready later, and a 50-task run started a second afterwards
waits until the backlog has drained. Fair scheduling shares the worker slots between **tenants** by weight, so a
large run slows the others down by its share and not by its size. It is on by default and does not refuse or delay
any run, trigger firing or tenant.

See [ADR 0010](adr/0010-fair-scheduling.md) for the design, the claim statement, the bounds and the tests, and
[api.md](api.md) for general request conventions.

## Tenants, priority and weights

- **Tenant.** A label on a run, used only for scheduling. It is not a security boundary: there is still one operator
  token. A tenant can stand for a customer, a team or a queue. Keys match `^[A-Za-z0-9][A-Za-z0-9._-]{0,99}$`.
  Tenants need no registration; a run may name any key.
- **Priority.** 0 to 9, default 5, higher first. It orders the work **inside one tenant** and never against another
  tenant (see [Priority within a tenant](#priority-within-a-tenant)).
- **Weight.** 1 to 100, default 1, set per tenant. A tenant with weight 3 is entitled to three times the slots of a
  tenant with weight 1 while both have work waiting. A tenant without a weight row has weight 1.

Tenant and priority are fixed when the run is created and copied onto its task rows. Where the values come from,
first match wins:

1. The start request (`POST /workflows/{name}/runs`) or the re-run request (`POST /runs/{id}/rerun`).
2. The trigger (`tenant` and `priority` on `POST`/`PUT /triggers`), for every run it starts. A webhook payload
   mapping cannot set either: an outside caller does not choose its share.
3. The workflow definition's `scheduling` block:

   ```json
   { "name": "etl", "scheduling": { "tenant": "billing", "priority": 7 }, "tasks": [ ... ] }
   ```

4. The default: the workflow name as the tenant, priority 5. Out of the box, workflows therefore share the pool
   fairly with each other.

Fan-out children inherit from their source task. A re-run takes the source run's values unless its request sets them.
Changing the priority of a live run is not supported.

## How the fair share works

The shared resource is the **slot**, a running task. When a worker has free slots, it hands them to the tenants that
have work waiting one at a time: the next slot goes to the tenant whose `running / weight` would be lowest after
taking it. A tenant with long tasks therefore does not get more of the pool than one with short tasks.

- If a tenant needs fewer slots than its share, the rest is shared among the others by weight.
- When one tenant is alone, it gets everything. The claim never returns nothing because of fairness while there are
  tasks it could take; if the fair candidates are held by concurrent claims, it takes the oldest ready tasks.
- There is no preemption. A tenant that holds every slot with one-hour tasks keeps them until they finish; fairness
  decides who gets the next free slot.
- Every claim works this out from the task rows in its own snapshot: no dispatcher, no shared counter, and it does
  not depend on the leader. A weight change applies from the next claim.
- Fairness is approximate in one stated way: claims at the same moment see the same counts, so a tenant can exceed
  its share by up to one batch per claim in flight, and the next claims correct it. Ties are broken by a hash of
  worker and tenant so concurrent workers spread over equally served tenants.

With one tenant and one priority the order is the same as the old first-in, first-out claim.

## Priority within a tenant

Inside a tenant the claim takes the highest priority first and the oldest task first within a priority. A tenant that
marks everything 9 gains nothing over other tenants, so priority cannot be used to get around the fair share.

Because the default tenant is the workflow name, priority does not order runs of *different* workflows unless they
share a tenant. To let priority order several workflows, give them one tenant. Low priority can wait indefinitely
behind higher-priority work of its own tenant.

## Configuration

| Property | Environment | Default |
|---|---|---|
| `flowyard.worker.claim-policy` | `FLOWYARD_WORKER_CLAIM_POLICY` | `fair` (`fifo`: the previous statement, byte for byte) |
| `flowyard.worker.claim-slack` | `FLOWYARD_WORKER_CLAIM_SLACK` | 16 (0 to 1000) |
| `flowyard.worker.claim-max-tenants` | `FLOWYARD_WORKER_CLAIM_MAX_TENANTS` | 64 (1 to 10000) |
| `flowyard.scheduling.sample-interval` | `FLOWYARD_SCHEDULING_SAMPLE_INTERVAL` | 5s |
| `flowyard.scheduling.sample-retention` | `FLOWYARD_SCHEDULING_SAMPLE_RETENTION` | 1h |
| `flowyard.scheduling.ready-count-cap` | `FLOWYARD_SCHEDULING_READY_COUNT_CAP` | 10000 |
| `flowyard.scheduling.metrics-max-tenants` | `FLOWYARD_SCHEDULING_METRICS_MAX_TENANTS` | 20 |

- **`claim-policy=fifo`** is the switch back to the old global first-in, first-out claim, per worker. Workers with
  different policies can share a database; every claim stays correct, and fairness covers the slots of the `fair`
  workers.
- **`claim-slack`** is how many extra rows a claim reads per chosen lane, so rows held by concurrent claims can be
  passed over.
- **`claim-max-tenants`** bounds the work of one claim. It walks the lanes of at most this many tenants, starting
  after the tenant it served last and wrapping around, so successive claims rotate over any number of tenants.
- The `sample-*` and `ready-count-cap` settings belong to the leader's sampler (below). Available and delayed counts
  are capped per tenant and shown as "10,000+" past the cap. `metrics-max-tenants` limits the tenants exported with
  their own metric series.

The API and the worker refuse to start with values outside these ranges.

## REST endpoints

Every route needs the operator token.

| Endpoint | Purpose |
|---|---|
| `GET /scheduling[?tenant=KEY]` | Overview from the latest sample plus current weights: per tenant weight, running, available, delayed, oldest wait, fair slots and share, actual share and available tasks per priority; also `sampledAt` and `sampleAgeMillis`. |
| `GET /scheduling/samples?minutes=60` | The sample series (1 to 1440 minutes), oldest first, for the chart. |
| `GET /scheduling/tenants` | The stored weights and descriptions. |
| `PUT /scheduling/tenants/{tenant}` | Set `weight` (1 to 100) and an optional `description` (at most 500 characters). `200` with the row. |
| `DELETE /scheduling/tenants/{tenant}` | Back to weight 1; `204`, idempotent. Runs are not touched. |
| `POST /workflows/{name}/runs` | Optional `tenant` and `priority` next to `params` and `version`. |
| `POST /runs/{id}/rerun` | Optional `tenant` and `priority`. |
| `POST /triggers`, `PUT /triggers/{id}` | Optional `tenant` and `priority` (null falls back to the definition). |
| `GET /runs`, `GET /runs/{id}` | Runs carry `tenant` and `priority`; `GET /runs?tenant=KEY` filters. |
| `GET /internals/claim-plan?policy=fifo\|fair` | Claim plan of the chosen policy; the fair one reports `lanesWalked`. |

A key or priority out of range answers `400`; nothing in scheduling ever refuses a run. A weight change publishes
the event `tenant.changed`, and `trigger.changed` carries the two new fields.

## Metrics and Grafana

| Metric | Type | Meaning |
|---|---|---|
| `flowyard_tenant_tasks{tenant,state}` | gauge, leader only | Tasks per tenant, `state` being `running`, `available` or `delayed`. |
| `flowyard_tenant_oldest_wait_seconds{tenant}` | gauge, leader only | Age of the oldest available task of the tenant. |
| `flowyard_tenant_weight{tenant}` | gauge, leader only | The tenant's weight. |
| `flowyard_claim_fallbacks_total` | counter, worker | Fair claims that came back short and were followed by a plain claim. |
| `flowyard_claim_tail_rows_total` | counter, worker | Rows a fair claim took from its first-in, first-out tail. |

The tenant gauges cover the `metrics-max-tenants` busiest tenants; the rest are summed under `tenant="_other"`, so
the label count stays bounded. The Grafana dashboard has a **Tenants** row with the running slots per tenant
(stacked) and the oldest wait per tenant. Task spans carry `flowyard.tenant` and `flowyard.priority`.

## The Scheduling page

*Scheduling* in the dashboard navigation, next to *Triggers*:

![Scheduling page: five tenants with weights 3, 2, 1, 1 and 1 share 8 worker slots; the stacked chart shows running tasks per tenant over 15 minutes with the selected tenant's fair share as a dashed line, and the table lists weight, running, available and oldest wait per tenant with a bar of actual against fair share](images/app/16-scheduling.png)

- **Fairness chart.** Running slots per tenant over the last 60 minutes, stacked, with each tenant's fair share as a
  reference line, so who held the pool and who should have read together.
- **Tenant table.** Weight (editable in place), running, available, delayed, oldest wait, and actual against fair
  share as a bar. Select a tenant to see its available tasks by priority. A tenant that has waited more than 10
  seconds while holding less than its fair share is flagged as waiting.
- **Freshness.** The page shows the age of the sample and polls every 5 seconds while visible; a weight change
  refreshes at once.
- The runs list shows a tenant chip and priority and can filter by tenant; the run page links the tenant to this
  page; the start run panel and the trigger form have optional tenant and priority fields with a note that priority
  orders runs within that tenant only.

The charts read samples written by the leader replica every `sample-interval` into an unlogged table kept for
`sample-retention`. A leaderless gap is a gap in the chart; after a database crash the table is empty and restarts
with the next sample. Claiming does not depend on any of this.

## Limits

- **No per-tenant concurrency caps** and no preemption of running tasks.
- **Approximate share.** Within one batch per claim in flight, converging as tasks finish; see above.
- **Many tenants.** One claim walks at most `claim-max-tenants` tenants. Beyond that, fairness holds among the tenants
  each claim sees, the oldest tasks of any tenant are still served, and nothing is refused.
- **Crashed workers.** Their tasks count as running for their tenant until the lease reaper reclaims them.
- **Priority is fixed per run** and orders work only within a tenant.
- **Samples are capped.** Counts stop at `ready-count-cap` per tenant and the chart keeps one hour.
- **Existing runs** created before the upgrade belong to the tenant `default` with priority 5.
- Tenant is not a security boundary: anyone with the operator token can read and set every tenant.
