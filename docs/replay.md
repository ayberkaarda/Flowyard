# Run replay and re-run from a node

Every run created by this version records how it got where it is: each change of the run's state, each change of a
task's state and each fan-out expansion, in the transaction that made it. The dashboard plays that history back on
the run's graph, one change at a time, and from any task of a run that has finished you can start a new run that
reuses the outputs of everything upstream and runs only what is left.

See [api.md](api.md#run-history) for the request and response shapes and [ADR 0009](adr/0009-run-replay.md) for the
design, the proofs of the ordering and the tests.

## What is recorded

| Entry | Written when |
|---|---|
| `RUN_CREATED` | The run is created: its workflow version, params, origin (API, trigger or re-run) and the initial state of every task. |
| `TASK_STATE` | A task changes state: the state, attempt, worker and error after the change, and, when a running attempt ended, how it ended (`SUCCEEDED`, `RETRY` with `HANDLER_ERROR`, `ATTEMPT_TIMEOUT` or `LEASE_EXPIRED`, `DEAD`, `CANCELLED`, `RELEASED` (not counted) or `ENDED_UNRECORDED`). |
| `RUN_STATE` | The run changes state. |
| `FAN_OUT_EXPANDED` | A fan-out source succeeded and its children were created, in the same transaction. |

Changes made by the rare paths carry a cause: `CANCEL` (run cancellation), `REQUEUE` (dead-letter requeue),
`REAPER` (an expired lease was reclaimed) and `SWEEP` (the safety sweep). Lease renewals and log lines are not
recorded; the task drawer in replay shows the log lines of the attempt up to the time of the selected change.

Recording cannot be switched off and adds no lock, commit or round trip to the hot transactions. Runs created before
the upgrade have no history: the run page shows "No history recorded for this run."

## What the order means

The history of a run is a list of entries numbered from 1 (`seq`), grouped into the database transactions that made
them (`tx`). The order is causal, not the order of commits:

- The changes of one task, and of the run itself, appear in exactly the order they happened.
- The entries of one transaction are always next to each other, and the dashboard never shows half a transaction.
- A change comes after every change it depended on: a child becomes ready after its parent succeeded, a join after
  the fan-out that created its inputs, a retry after the failed attempt.
- Two unrelated changes, such as two sibling tasks finishing on two workers, can appear in either order. Their
  position says nothing about which committed first, and the timestamps along the list are not always increasing.

This is why the scrubber is labelled "Changes in order, not a time axis". The order is decided from the committed
data alone, so every replica and every reader sees the same list.

A change reaches the history after its transaction has finished and nothing that sorts before it can still appear,
normally within a second. The leader replica does this work; a history read never waits for it.

## Live and at rest

A run is **at rest** when it is `SUCCEEDED`, `FAILED` or `CANCELLED` and none of its tasks is `PENDING`, `READY` or
`RUNNING`. Otherwise it is **live**. A `FAILED` run is still live while tasks in independent branches finish; the
replay keeps following it until they have.

- **Replaying a live run.** The replay trails the live view by the settling delay. It loads new changes on every event
  of the run (debounced 250 ms) and at least every 2 s. While you are at the end it stays *At live* and play follows
  new changes; "Changes appear here once their transactions have settled." is shown while nothing has arrived yet.
- **Replaying a run at rest.** Once the history is complete, polling stops. A dead-letter requeue makes the run live
  again, and the replay picks up the new changes.

Up to 20,000 entries are loaded into the browser. For a longer history, pages around the selected position are
loaded on demand and a jump asks the server for the state at that change.

## The scrubber

Open a run and choose **Replay** next to **Live** under the run's name. The graph then shows the run as of one
change, and the panel beside it lists what that change did.

![Replay of a failed thumbnails run at change 5 of 10: resize[1] has failed attempt 1 and is ready for attempt 2, its siblings are running, collect waits with 0 of 4 in; the readout shows the entry with the error, the task drawer shows resize[1] as of change 5 with its own changes, and the scrubber below has ticks for failed attempts](images/app/15-replay.png)

- **Positions are transactions.** The track runs from change 1 (the run was created) to the last complete change. The
  graph shows the task states folded up to that change; fan-out children appear from the change that created them;
  the tasks the change touched are highlighted, and the run state is shown as "... at this change".
- **Ticks.** A red triangle marks a failed attempt, a diamond a change with a cause. A history cut at the cap ends with
  "History truncated here".
- **Readout.** "Change N of M", the time of the change (absolute and from run start) and its entries: task, previous
  and new state, attempt, worker, cause, how the attempt ended (for example "Attempt 1 by worker-1 failed:
  HANDLER_ERROR, retry scheduled", "released, not counted", "ended, reason not recorded"), the lease deadline or
  retry time "as set at this change", and the error.
- **Task drawer.** Pick a task on the graph to see it as of this change, its own changes and its log up to here.
- **Play.** Play advances one change at a time, using the real gaps between changes scaled by the speed (0.5x, 1x,
  10x by default, 50x), each gap capped at 2 s. It stops at the end, except on a live run, where it stays at live.
  Stepping back leaves live; **Go live** returns.

### Keys

| Key | Action |
|---|---|
| Left / Right | Previous / next change |
| Home / End | First / last change |
| Space | Play or pause |
| `[` / `]` | Previous / next change of the selected task |

The scrubber is a slider for assistive technology ("change 17 of 42, resize[0] RUNNING"), and transitions are off
when the system asks for reduced motion.

### Deep links

The position is kept in the address: `/runs/{id}?replay=17` opens change 17, and `/runs/{id}?replay=` opens the end
(at live while the history is still growing). A number beyond the last change opens the last one. Copy the address
to share an exact moment of a run.

## Gaps, pruned and truncated history

- **Retention.** The history of a run at rest is deleted 30 days (`flowyard.history.retention`) after its last entry.
  A run whose history was pruned in part offers **History** instead of **Replay**: the stored entries are listed with
  "Entries 1 to N were removed by retention. The rest can be listed, not replayed." There is no scrubber, because
  the states cannot be rebuilt without the start. A fully pruned history says "Every entry of this history was
  removed by retention." A live run is never pruned; a requeue restarts the clock.
- **Gaps.** If retention deletes entries while you are reading, the history API answers `gap: true`; the dashboard
  drops what it folded and shows the stored list. It never folds across a gap.
- **Truncation.** A run records at most 200,000 entries (`flowyard.history.max-entries-per-run`, fixed when the run is
  created; a 10,000-task run without retries makes about 30,000). Later transactions are dropped whole, the track ends
  with "History truncated here", and the history still becomes complete.

## Re-run from a node

In the task drawer of a run at rest, **Re-run from here** opens a dialog with the plan for a new run that starts at
that task. Any row of the run can be chosen: a task of the definition or a fan-out child such as `resize[3]`. While
the run is not at rest the action is disabled with the reason, for example "2 tasks of this failed run are still
running."

Every task of the source run gets exactly one plan:

| Plan | Shown as | Which tasks | In the new run |
|---|---|---|---|
| `RERUN` | Re-run: this task and everything after it | The chosen task and all its descendants | Created again and run. |
| `DROP` | Drop: recreated by the fan-out | Fan-out children whose source is re-run | Not created; the source creates a fresh set when it succeeds again. |
| `COPY` | Copy: output reused | Every other task that succeeded | Inserted `SUCCEEDED` with the source's input and output; never executed. |
| `RUN` | Run: did not succeed in the source; runs again | Every other task (dead, upstream-failed or cancelled) | Created again and run like any task. |

Failed or cancelled ancestors of the chosen task are in `RUN` and run before it, so the chosen task waits until they
succeed. Choosing one fan-out child keeps its source and its succeeded siblings, re-runs that child and the joins after
it. Copied tasks are marked on the graph and in the drawer ("Copied from", with a link to the source task), in live
and in replay mode.

- **Workflow version.** The new run uses the source's exact version, never a newer one; the dialog says "latest is
  version N, not used" when there is one.
- **Params.** The editor is prefilled with the source's params. What you enter is merged over them by top-level key.
  Copied outputs were computed with the source's params, and the dialog says so.
- **Lineage.** The new run's page shows "Re-run of Run ... from task"; the source lists its re-runs under
  **Re-runs**. `GET /runs?rerunOf={id}` lists them through the API, and the event `run.rerun_created` reaches
  streams of either run.

### Idempotency

`POST /runs/{id}/rerun` accepts an `Idempotency-Key` header (1 to 200 visible ASCII characters). A second request with
the same key and the same body answers `200` with `"duplicate": true` and the run the first one created, even if the
source has been requeued since; the same key with a different body answers `409`. Bodies are compared exactly as
stored: absent, `null` and `{}` params are the same, but `1` and `1.0` are different. Without the header every request
creates a run. The dashboard generates one key when the dialog opens, so pressing twice still makes one run.

### Limits

The size of the new run is checked against the limits of run creation: the rows to insert plus, for every fan-out that
can still expand, `min(maxItems, max-fan-out-items)` children must fit `max-run-tasks` and `max-edges`. The dialog shows
both meters; over a limit, the preview is not allowed and the request answers `400`.

## Configuration

| Property | Environment | Default |
|---|---|---|
| `flowyard.history.sequencer-interval` | `FLOWYARD_HISTORY_SEQUENCER_INTERVAL` | 250ms (50ms to 5s) |
| `flowyard.history.sequencer-batch-runs` | - | 100 |
| `flowyard.history.sequencer-batch-rows` | - | 5000 (500 to 50000) |
| `flowyard.history.sequencer-max-units` | - | 20 |
| `flowyard.history.max-entries-per-run` | `FLOWYARD_HISTORY_MAX_ENTRIES_PER_RUN` | 200000 (at least 1000) |
| `flowyard.history.retention` | `FLOWYARD_HISTORY_RETENTION` | 30d (`0` keeps forever; else at least 1h) |
| `flowyard.history.prune-interval` | - | 10m |
| `flowyard.history.prune-batch` | - | 5000 |
| `flowyard.history.page-max` | - | 2000 (at most 10000) |
| `flowyard.rerun.enabled` | `FLOWYARD_RERUN_ENABLED` | true |
| `flowyard.rerun.statement-timeout` / `lock-timeout` | - | 10s / 2s |

The API refuses to start with values outside these ranges. `max-entries-per-run` is copied into a run when it is
created, so a change affects only later runs. With `flowyard.rerun.enabled=false` both re-run routes answer `404` and
the dashboard explains that re-run is turned off on this deployment.

## Metrics

| Metric | Type | Meaning |
|---|---|---|
| `flowyard_history_entries_total{kind}` | counter | Entries sequenced by this replica. |
| `flowyard_history_discarded_entries_total{reason}` | counter | `truncated` (beyond the cap) or `unrecorded` (run without history). |
| `flowyard_history_sequence_lag_seconds` | histogram | Time from a change to its arrival in the history. |
| `flowyard_history_sequencer_unit_seconds` | histogram | One unit of sequencer work (one run, one transaction). |
| `flowyard_history_sequencer_failures_total` | counter | Units that failed or timed out. |
| `flowyard_history_settle_lag_seconds` | gauge, leader only | Age of the oldest point the sequencer is still waiting on (0 when none). |
| `flowyard_history_inbox_oldest_seconds` | gauge, leader only | Age of the oldest change not yet in a history (0 when none). |
| `flowyard_history_pruned_entries_total` | counter | Entries deleted by retention. |
| `flowyard_reruns_total{result}` | counter | `created`, `duplicate`, `conflict`, `not_at_rest`, `invalid`, `busy`. |

`flowyard_leader_loop_last_pass_timestamp_seconds{loop}` also reports `history-sequencer` and `history-pruner`. A
useful alert is `max(flowyard_history_inbox_oldest_seconds) > 30` for 2 minutes.

## Troubleshooting

| Symptom | Cause and next step |
|---|---|
| No **Replay** button, "No history recorded for this run." | The run was created before the upgrade. Its history cannot be rebuilt. |
| **History** instead of **Replay** | Retention removed the start of the history. Raise `flowyard.history.retention` for future runs if you need longer. |
| The replay lags behind the live view, or new changes stop arriving | Check `flowyard_history_inbox_oldest_seconds`. With a high `flowyard_history_settle_lag_seconds`, a long open transaction anywhere in the PostgreSQL cluster (also another database or a prepared transaction) holds the history back; nothing is lost and it catches up when that transaction ends. With a settle lag of zero, the sequencer is not running: check that a leader exists (`GET /cluster`) and the `history-sequencer` loop timestamp. |
| The track ends with "History truncated here" | The run reached `max-entries-per-run`. Later changes are not in the history; the run itself is unaffected. |
| Two changes appear in an unexpected order | They are unrelated (for example two siblings on two workers). Only the order of dependent changes is guaranteed; see [What the order means](#what-the-order-means). |
| **Re-run from here** is disabled | The run is not at rest: it is still running, or tasks of a failed run are still pending, ready or running. Wait, or cancel the run. |
| Re-run answers `404` | Unknown run, or `FLOWYARD_RERUN_ENABLED=false`. |
| Re-run answers `400` | Malformed `Idempotency-Key`, unknown fields, `params` not an object, `fromTask` not a row of the run (a fan-out key such as `resize` is not a row; use `resize[3]`), or the new run would exceed the run limits. |
| Re-run answers `409` | The key was used with a different body, the source run is not at rest, or its workflow version is missing. |
| Re-run answers `503` | The source run stayed locked (for example by a requeue). Honor `Retry-After: 1` and retry with the same `Idempotency-Key`. |
| A copied task's output is stale | Copied outputs were computed with the source run's params and inputs. Re-run from that task, or from an earlier one, to compute it again. |
