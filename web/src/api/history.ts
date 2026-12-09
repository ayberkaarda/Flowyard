import { isTaskState, type TaskState } from '../domain/taskState';
import { apiGet, apiGetText, apiPostRaw } from './client';
import { arr, obj, toRerunOrigin, toRunDetail } from './normalize';
import { rawMember } from './rawJson';
import type { RunDetail, RunRerunOrigin } from './types';

/**
 * Typed client for run history (ADR 0009): history pages, snapshots, the re-run preview and the
 * re-run itself. Everything is read through normalisers so a partial answer never breaks a view.
 */

export type HistoryKind = 'RUN_CREATED' | 'RUN_STATE' | 'TASK_STATE' | 'FAN_OUT_EXPANDED';

export type AttemptOutcome = 'SUCCEEDED' | 'RELEASED' | 'RETRY' | 'ENDED_UNRECORDED' | 'DEAD' | 'CANCELLED';

export interface AttemptEnded {
  attempt: number;
  workerId: string | null;
  outcome: AttemptOutcome;
  failure: string | null;
}

export interface CreatedTask {
  taskId: string;
  key: string;
  state: TaskState;
  fanOut: { key: string; index: number } | null;
  copiedFromTaskId: string | null;
}

export type RunOrigin =
  | { kind: 'API' }
  | { kind: 'TRIGGER'; triggerId: string; triggerSource: string }
  | { kind: 'RERUN'; sourceRunId: string; fromTaskKey: string };

export interface RunCreatedData {
  state: string;
  workflow: { id: string; name: string; version: number };
  origin: RunOrigin;
  tasks: CreatedTask[];
}

export interface RunStateData {
  state: string;
  previousState: string | null;
}

export interface TaskStateData {
  state: TaskState;
  previousState: TaskState | null;
  attempt: number;
  workerId: string | null;
  error: string | null;
  errorTruncated: boolean;
  leaseUntil: string | null;
  availableAt: string | null;
  attemptEnded: AttemptEnded | null;
}

export interface FanOutExpandedData {
  fanOut: string;
  count: number;
  tasks: { taskId: string; key: string; index: number }[];
}

interface EntryBase {
  seq: number;
  tx: number;
  txEnd: boolean;
  ts: string;
  cause: string | null;
  taskId: string | null;
  taskKey: string | null;
}

export type HistoryEntry =
  | (EntryBase & { kind: 'RUN_CREATED'; data: RunCreatedData })
  | (EntryBase & { kind: 'RUN_STATE'; data: RunStateData })
  | (EntryBase & { kind: 'TASK_STATE'; data: TaskStateData })
  | (EntryBase & { kind: 'FAN_OUT_EXPANDED'; data: FanOutExpandedData });

export interface HistoryPage {
  runId: string;
  recorded: boolean;
  replayable: boolean;
  runState: string;
  live: boolean;
  caughtUp: boolean;
  complete: boolean;
  firstSeq: number;
  lastSeq: number;
  lastTx: number;
  truncatedAfterSeq: number | null;
  droppedCount: number;
  prunedAt: string | null;
  entries: HistoryEntry[];
  nextAfterSeq: number;
  hasMore: boolean;
  gap: boolean;
}

export interface SnapshotTask {
  id: string;
  key: string;
  state: TaskState;
  attempt: number;
  workerId: string | null;
  error: string | null;
  fanOut: { key: string; index: number } | null;
  copiedFromTaskId: string | null;
  createdTx: number;
  lastChangeTx: number;
}

export interface HistorySnapshot {
  runId: string;
  tx: number;
  seq: number;
  ts: string;
  runState: string;
  workflow: { id: string; name: string; version: number };
  tasks: SnapshotTask[];
  edges: { parent: string; child: string; fanOut: string | null }[];
  fanOuts: { key: string; expanded: boolean; count: number | null }[];
}

export type RerunPlan = 'COPY' | 'RERUN' | 'RUN' | 'DROP';
export const RERUN_PLANS: readonly RerunPlan[] = ['COPY', 'RERUN', 'RUN', 'DROP'];

export interface RerunPreviewTask {
  key: string;
  sourceTaskId: string;
  sourceState: TaskState;
  plan: RerunPlan;
  initialState: TaskState | null;
}

export interface RerunPreview {
  sourceRunId: string;
  sourceState: string;
  allowed: boolean;
  reason: string | null;
  fromTask: { taskId: string; key: string; fanOut: { key: string; index: number } | null };
  workflow: { id: string; name: string; version: number; latestVersion: number };
  paramsNote: string | null;
  counts: Record<RerunPlan, number>;
  size: { tasks: number; edges: number; maxRunTasks: number; maxEdges: number };
  tasks: RerunPreviewTask[];
}

export interface RerunResult {
  run: RunDetail;
  rerun: RunRerunOrigin | null;
  duplicate: boolean;
}

type Obj = Record<string, unknown>;
const s = (v: unknown, fallback = ''): string => (typeof v === 'string' ? v : fallback);
const sn = (v: unknown): string | null => (typeof v === 'string' && v !== '' ? v : null);
const n = (v: unknown, fallback = 0): number => (typeof v === 'number' && Number.isFinite(v) ? v : fallback);
const nn = (v: unknown): number | null => (typeof v === 'number' && Number.isFinite(v) ? v : null);
const state = (v: unknown): TaskState => (isTaskState(v) ? v : 'PENDING');

function fanOutRef(value: unknown): { key: string; index: number } | null {
  const o = obj(value);
  const key = s(o.key);
  const index = o.index;
  return key && typeof index === 'number' && Number.isInteger(index) && index >= 0 ? { key, index } : null;
}

function workflowOf(value: unknown): { id: string; name: string; version: number } {
  const o = obj(value);
  return { id: s(o.id), name: s(o.name), version: n(o.version, 1) };
}

const OUTCOMES: readonly string[] = ['SUCCEEDED', 'RELEASED', 'RETRY', 'ENDED_UNRECORDED', 'DEAD', 'CANCELLED'];

function toAttemptEnded(value: unknown): AttemptEnded | null {
  if (typeof value !== 'object' || value === null) return null;
  const o = obj(value);
  if (typeof o.outcome !== 'string' || !OUTCOMES.includes(o.outcome)) return null;
  return { attempt: n(o.attempt), workerId: sn(o.workerId), outcome: o.outcome as AttemptOutcome, failure: sn(o.failure) };
}

function toOrigin(value: unknown): RunOrigin {
  const o = obj(value);
  if (o.kind === 'TRIGGER') return { kind: 'TRIGGER', triggerId: s(o.triggerId), triggerSource: s(o.triggerSource) };
  if (o.kind === 'RERUN') return { kind: 'RERUN', sourceRunId: s(o.sourceRunId), fromTaskKey: s(o.fromTaskKey) };
  return { kind: 'API' };
}

/** One history entry, or null when its kind is unknown (an older client never folds what it can't read). */
export function toHistoryEntry(raw: unknown): HistoryEntry | null {
  const o = obj(raw);
  const d: Obj = obj(o.data);
  const base: EntryBase = {
    seq: n(o.seq),
    tx: n(o.tx),
    txEnd: o.txEnd === true,
    ts: s(o.ts),
    cause: sn(o.cause),
    taskId: sn(o.taskId),
    taskKey: sn(o.taskKey),
  };
  switch (o.kind) {
    case 'RUN_CREATED':
      return {
        ...base,
        kind: 'RUN_CREATED',
        data: {
          state: s(d.state, 'RUNNING'),
          workflow: workflowOf(d.workflow),
          origin: toOrigin(d.origin),
          tasks: arr(d.tasks).map((t) => {
            const to = obj(t);
            return { taskId: s(to.taskId), key: s(to.key), state: state(to.state), fanOut: fanOutRef(to.fanOut), copiedFromTaskId: sn(to.copiedFromTaskId) };
          }),
        },
      };
    case 'RUN_STATE':
      return { ...base, kind: 'RUN_STATE', data: { state: s(d.state), previousState: sn(d.previousState) } };
    case 'TASK_STATE':
      return {
        ...base,
        kind: 'TASK_STATE',
        data: {
          state: state(d.state),
          previousState: isTaskState(d.previousState) ? d.previousState : null,
          attempt: n(d.attempt),
          workerId: sn(d.workerId),
          error: sn(d.error),
          errorTruncated: d.errorTruncated === true,
          leaseUntil: sn(d.leaseUntil),
          availableAt: sn(d.availableAt),
          attemptEnded: toAttemptEnded(d.attemptEnded),
        },
      };
    case 'FAN_OUT_EXPANDED':
      return {
        ...base,
        kind: 'FAN_OUT_EXPANDED',
        data: {
          fanOut: s(d.fanOut),
          count: n(d.count),
          tasks: arr(d.tasks)
            .map((t) => {
              const to = obj(t);
              return { taskId: s(to.taskId), key: s(to.key), index: n(to.index) };
            })
            .sort((a, b) => a.index - b.index),
        },
      };
    default:
      return null;
  }
}

export function toHistoryPage(raw: unknown): HistoryPage {
  const o = obj(raw);
  const entries = arr(o.entries)
    .map(toHistoryEntry)
    .filter((e): e is HistoryEntry => e !== null);
  return {
    runId: s(o.runId),
    recorded: o.recorded === true,
    replayable: o.replayable === true,
    runState: s(o.runState, 'RUNNING'),
    live: o.live === true,
    caughtUp: o.caughtUp === true,
    complete: o.complete === true,
    firstSeq: n(o.firstSeq),
    lastSeq: n(o.lastSeq),
    lastTx: n(o.lastTx),
    truncatedAfterSeq: nn(o.truncatedAfterSeq),
    droppedCount: n(o.droppedCount),
    prunedAt: sn(o.prunedAt),
    entries,
    nextAfterSeq: n(o.nextAfterSeq),
    hasMore: o.hasMore === true,
    gap: o.gap === true,
  };
}

export function toHistorySnapshot(raw: unknown): HistorySnapshot {
  const o = obj(raw);
  return {
    runId: s(o.runId),
    tx: n(o.tx),
    seq: n(o.seq),
    ts: s(o.ts),
    runState: s(o.runState, 'RUNNING'),
    workflow: workflowOf(o.workflow),
    tasks: arr(o.tasks).map((t) => {
      const to = obj(t);
      return {
        id: s(to.id),
        key: s(to.key),
        state: state(to.state),
        attempt: n(to.attempt),
        workerId: sn(to.workerId),
        error: sn(to.error),
        fanOut: fanOutRef(to.fanOut),
        copiedFromTaskId: sn(to.copiedFromTaskId),
        createdTx: n(to.createdTx),
        lastChangeTx: n(to.lastChangeTx),
      };
    }),
    edges: arr(o.edges).map((e) => {
      const eo = obj(e);
      return { parent: s(eo.parent), child: s(eo.child), fanOut: sn(eo.fanOut) };
    }),
    fanOuts: arr(o.fanOuts).map((f) => {
      const fo = obj(f);
      return { key: s(fo.key), expanded: fo.expanded === true, count: nn(fo.count) };
    }),
  };
}

function isPlan(v: unknown): v is RerunPlan {
  return typeof v === 'string' && (RERUN_PLANS as readonly string[]).includes(v);
}

export function toRerunPreview(raw: unknown): RerunPreview {
  const o = obj(raw);
  const counts = obj(o.counts);
  const size = obj(o.size);
  const from = obj(o.fromTask);
  const wf = obj(o.workflow);
  return {
    sourceRunId: s(o.sourceRunId),
    sourceState: s(o.sourceState),
    allowed: o.allowed === true,
    reason: sn(o.reason),
    fromTask: { taskId: s(from.taskId), key: s(from.key), fanOut: fanOutRef(from.fanOut) },
    workflow: { ...workflowOf(wf), latestVersion: n(wf.latestVersion, n(wf.version, 1)) },
    paramsNote: sn(o.paramsNote),
    counts: { COPY: n(counts.COPY), RERUN: n(counts.RERUN), RUN: n(counts.RUN), DROP: n(counts.DROP) },
    size: { tasks: n(size.tasks), edges: n(size.edges), maxRunTasks: n(size.maxRunTasks), maxEdges: n(size.maxEdges) },
    tasks: arr(o.tasks)
      .map((t) => {
        const to = obj(t);
        return {
          key: s(to.key),
          sourceTaskId: s(to.sourceTaskId),
          sourceState: state(to.sourceState),
          plan: isPlan(to.plan) ? to.plan : null,
          initialState: isTaskState(to.initialState) ? to.initialState : null,
        };
      })
      .filter((t): t is RerunPreviewTask => t.plan !== null && t.key !== ''),
  };
}

export function toRerunResult(raw: unknown): RerunResult {
  const o = obj(raw);
  return { run: toRunDetail(o.run), rerun: toRerunOrigin(o.rerun), duplicate: o.duplicate === true };
}

/** The documented default page size; the server's own maximum may be larger. */
export const HISTORY_PAGE = 500;

const runPath = (runId: string) => `/runs/${encodeURIComponent(runId)}`;

export async function fetchHistoryPage(runId: string, afterSeq: number, signal?: AbortSignal, limit = HISTORY_PAGE): Promise<HistoryPage> {
  const q = new URLSearchParams({ afterSeq: String(afterSeq), limit: String(limit) });
  return toHistoryPage(await apiGet(`${runPath(runId)}/history?${q.toString()}`, signal));
}

export async function fetchHistorySnapshot(runId: string, tx: number, signal?: AbortSignal): Promise<HistorySnapshot> {
  return toHistorySnapshot(await apiGet(`${runPath(runId)}/history/snapshot?tx=${String(tx)}`, signal));
}

export async function fetchRerunPreview(runId: string, fromTask: string, signal?: AbortSignal): Promise<RerunPreview> {
  const q = new URLSearchParams({ fromTask });
  return toRerunPreview(await apiGet(`${runPath(runId)}/rerun-preview?${q.toString()}`, signal));
}

export interface RerunRequest {
  fromTask: string;
  /**
   * The params object as JSON text, sent exactly as written (merged over the source run's
   * params); omitted when the source's params are kept as they are.
   */
  paramsText?: string;
}

/** The request body text: params are spliced in verbatim so their numbers keep their literals. */
export function rerunBody(request: RerunRequest): string {
  const from = JSON.stringify(request.fromTask);
  return request.paramsText === undefined ? `{"fromTask":${from}}` : `{"fromTask":${from},"params":${request.paramsText.trim()}}`;
}

export async function postRerun(runId: string, request: RerunRequest, idempotencyKey: string): Promise<RerunResult> {
  return toRerunResult(await apiPostRaw(`${runPath(runId)}/rerun`, rerunBody(request), { 'Idempotency-Key': idempotencyKey }));
}

/** The source run's params as the API wrote them (null when absent), read without parsing numbers. */
export async function fetchRunParamsText(runId: string, signal?: AbortSignal): Promise<string | null> {
  const member = rawMember(await apiGetText(runPath(runId), signal), 'params');
  return member === null || member === 'null' ? null : member;
}
