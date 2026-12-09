import type { RerunPlan, RerunPreview, RerunPreviewTask } from '../../api/history';
import type { RunDetail } from '../../api/types';
import { isTerminalRunState } from '../../domain/taskState';

export const PLAN_META: Record<RerunPlan, { label: string; note: string }> = {
  COPY: { label: 'Copy', note: 'output reused' },
  RERUN: { label: 'Re-run', note: 'this task and everything after it' },
  RUN: { label: 'Run', note: 'did not succeed in the source; runs again' },
  DROP: { label: 'Drop', note: 'recreated by the fan-out' },
};

export const PLAN_ORDER: readonly RerunPlan[] = ['COPY', 'RERUN', 'RUN', 'DROP'];

export interface PlanGroup {
  plan: RerunPlan;
  label: string;
  note: string;
  tasks: RerunPreviewTask[];
}

/** The preview's tasks grouped by plan, in the order Copy, Re-run, Run, Drop; empty groups kept. */
export function groupPlan(preview: Pick<RerunPreview, 'tasks'>): PlanGroup[] {
  return PLAN_ORDER.map((plan) => ({ plan, ...PLAN_META[plan], tasks: preview.tasks.filter((t) => t.plan === plan) }));
}

/** Plan per task key, for colouring the graph. */
export function planByKey(preview: Pick<RerunPreview, 'tasks'>): Map<string, RerunPlan> {
  return new Map(preview.tasks.map((t) => [t.key, t.plan]));
}

const ACTIVE = new Set(['PENDING', 'READY', 'RUNNING']);

/** A run is at rest when it has ended and none of its tasks can still move. */
export function isAtRest(run: Pick<RunDetail, 'state' | 'tasks'>): boolean {
  return isTerminalRunState(run.state) && !run.tasks.some((t) => ACTIVE.has(t.state));
}

/** Why "Re-run from here" is disabled, or null when the run is at rest. */
export function notAtRestReason(run: Pick<RunDetail, 'state' | 'tasks'>): string | null {
  if (isAtRest(run)) return null;
  if (!isTerminalRunState(run.state)) return 'The run is still going. Re-run is offered once it has come to rest.';
  const running = run.tasks.filter((t) => t.state === 'RUNNING').length;
  const waiting = run.tasks.filter((t) => t.state === 'PENDING' || t.state === 'READY').length;
  const word = run.state.toLowerCase();
  const n = running + waiting;
  const tasks = `${String(n)} ${n === 1 ? 'task' : 'tasks'} of this ${word} run`;
  if (waiting === 0) return `${tasks} ${n === 1 ? 'is' : 'are'} still running.`;
  if (running === 0) return `${tasks} ${n === 1 ? 'is' : 'are'} still waiting to run.`;
  return `${tasks} have not finished: ${String(running)} running, ${String(waiting)} waiting.`;
}

/**
 * Reads the params editor. The text the dialog opened with means "keep the source's params"
 * (nothing is sent); anything else must be a JSON object.
 */
export function readParams(text: string, initial: string): { ok: true; params: Record<string, unknown> | undefined } | { ok: false; error: string } {
  if (text.trim() === initial.trim()) return { ok: true, params: undefined };
  if (text.trim() === '') return { ok: true, params: undefined };
  let parsed: unknown;
  try {
    parsed = JSON.parse(text) as unknown;
  } catch {
    return { ok: false, error: "This isn't valid JSON." };
  }
  if (typeof parsed !== 'object' || parsed === null || Array.isArray(parsed)) return { ok: false, error: 'Params must be a JSON object.' };
  return { ok: true, params: parsed as Record<string, unknown> };
}

export function paramsText(params: unknown): string {
  if (params === null || params === undefined) return '{}';
  return JSON.stringify(params, null, 2);
}
