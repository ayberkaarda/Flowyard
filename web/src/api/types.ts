import type { TaskState } from '../domain/taskState';

export interface Page<T> {
  items: T[];
  page: number;
  size: number;
  total: number;
}

export interface RunTask {
  id: string;
  key: string;
  handler: string;
  state: TaskState;
  attempt: number;
  maxAttempts: number;
  workerId: string | null;
  leaseUntil: string | null;
  availableAt: string | null;
  error: string | null;
  idempotencyKey: string | null;
  createdAt: string | null;
  updatedAt: string | null;
  startedAt: string | null;
  finishedAt: string | null;
  /** Client-side: when the current lease was taken or last renewed (from the event stream). */
  leaseRenewedAt: string | null;
  /** A materialised child of a fan-out: its fan-out key and item index. Null for a task of the definition. */
  fanOut: TaskFanOut | null;
  /** A row a re-run copied from its source run (output reused, not run again); null otherwise. */
  copiedFrom?: TaskCopiedFrom | null;
}

export interface TaskCopiedFrom {
  runId: string;
  taskId: string;
}

export interface TaskFanOut {
  key: string;
  index: number;
}

export interface RunEdge {
  parent: string;
  child: string;
  /** The fan-out key on a structural edge (source -> join). Such an edge is never drawn. */
  fanOut: string | null;
}

/** One fan-out template of the run's definition and whether its source has expanded it yet. */
export interface RunFanOut {
  key: string;
  /** Key of the task whose output holds the items. */
  from: string;
  path: string;
  handler: string;
  maxAttempts: number;
  maxItems: number;
  /** Keys of the tasks that depend on the fan-out. */
  joins: string[];
  expanded: boolean;
  /** Number of children once expanded, else null. */
  count: number | null;
}

/** The trigger firing that started a run (GET /runs/{id}.trigger); null for a run started by hand. */
export interface RunTrigger {
  id: string;
  name: string;
  kind: 'CRON' | 'WEBHOOK';
  firingId: number | null;
  source: 'SCHEDULE' | 'CATCH_UP' | 'MANUAL' | 'WEBHOOK';
  scheduledFor: string | null;
}

export interface RunDetail {
  id: string;
  workflow: { id: string; name: string; version: number };
  state: string;
  params: unknown;
  createdAt: string;
  finishedAt: string | null;
  taskCounts: Record<string, number>;
  tasks: RunTask[];
  edges: RunEdge[];
  fanOuts: RunFanOut[];
  /** Absent from APIs older than triggers. */
  trigger?: RunTrigger | null;
  /** The source of a re-run; null for any other run. Absent from APIs older than replay. */
  rerun?: RunRerunOrigin | null;
  /** The newest re-runs of this run. */
  reruns?: RunRerunRef[];
  /** What history the run has (absent from APIs older than replay). */
  history?: RunHistoryMeta | null;
  /** The fairness key the run is scheduled under (ADR 0010); null from APIs older than fair scheduling. */
  tenant?: string | null;
  /** 0 to 9, higher first within the tenant; null from older APIs. */
  priority?: number | null;
}

export interface RunRerunOrigin {
  sourceRunId: string;
  fromTaskKey: string;
  fromTaskId: string;
  copied: number;
  rerun: number;
  run: number;
  dropped: number;
  createdAt: string | null;
}

export interface RunRerunRef {
  runId: string;
  fromTaskKey: string;
  state: string;
  createdAt: string | null;
}

export interface RunHistoryMeta {
  recorded: boolean;
  replayable: boolean;
  firstSeq: number;
  lastSeq: number;
  lastTx: number;
  truncatedAfterSeq: number | null;
}

export interface RunSummary {
  id: string;
  workflowName: string;
  workflowVersion: number;
  state: string;
  createdAt: string;
  finishedAt: string | null;
  taskCounts: Record<string, number>;
  tenant?: string | null;
  priority?: number | null;
}

export interface WorkflowSummary {
  name: string;
  latestVersion: number;
  versionCount: number;
  updatedAt: string | null;
}

export interface WorkflowVersion {
  id: string;
  name: string;
  version: number;
  createdAt: string;
  definition: WorkflowDefinition;
  /** The definition's JSON exactly as the API sent it (numbers keep their literals); null when it could not be cut out. */
  definitionText?: string | null;
}

/** What `POST /workflows?dryRun=true` says a registration would do. */
export type DryRunOutcome = 'new-workflow' | 'new-version' | 'unchanged';

export interface DryRunResult {
  name: string;
  outcome: DryRunOutcome;
  version: number;
  /** The stored form the registration would produce, as the API sent it. */
  definitionText: string | null;
}

export interface WorkflowDetail {
  name: string;
  latest: WorkflowVersion;
  versions: { id: string; version: number; createdAt: string }[];
}

export interface FanOutDefinition {
  from: string;
  path?: string;
  maxItems?: number;
}

export interface WorkflowTaskDefinition {
  key: string;
  handler: string;
  dependsOn?: string[];
  fanOut?: FanOutDefinition;
  input?: unknown;
  maxAttempts?: number;
  idempotencyKey?: string;
  [extra: string]: unknown;
}

export interface WorkflowDefinition {
  name: string;
  tasks: WorkflowTaskDefinition[];
  [extra: string]: unknown;
}

export interface DeadLetter {
  task: { id: string; key: string; handler: string };
  run: { id: string; state: string };
  workflow: { name: string; version: number };
  reason: string | null;
  lastError: string | null;
  attempts: number;
  maxAttempts: number;
  movedAt: string;
}

export interface RequeueResult {
  taskId: string;
  state: string;
  attempt: number;
  runId: string;
  runState: string;
}

export interface AttemptSummary {
  attempt: number;
  firstTs: string | null;
  lastTs: string | null;
  workerId: string | null;
  outcome: string | null;
  /** Why an attempt ended early: HANDLER_ERROR, ATTEMPT_TIMEOUT, LEASE_EXPIRED. */
  reason: string | null;
}

/** GET /tasks/{id}: the only place a task's input and output are read (GET /runs/{id} omits them). */
export interface TaskDetail extends RunTask {
  runId: string;
  input: unknown;
  output: unknown;
  attempts: AttemptSummary[];
}

export interface LogLine {
  id: number;
  attempt: number;
  ts: string;
  level: string;
  message: string;
}

export interface LogPage {
  items: LogLine[];
  nextAfterId: number | null;
}

export interface Violation {
  code: string;
  path: string;
  message: string;
}

export interface EventTicket {
  ticket: string;
  expiresAt: string | null;
}

export interface Problem {
  type?: string;
  title?: string;
  status?: number;
  detail?: string;
  violations?: Violation[];
}
