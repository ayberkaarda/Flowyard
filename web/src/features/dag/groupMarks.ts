import type { RerunPlan } from '../../api/history';
import type { RunTask } from '../../api/types';

const PLAN_WORD: Record<RerunPlan, string> = { COPY: 'copy', RERUN: 're-run', RUN: 'run again', DROP: 'drop' };

export interface GroupMarks {
  changed: number;
  copied: number;
  plans: { plan: RerunPlan; count: number }[];
}

/** What a group stands for beyond states: changed here, copied, and the re-run plan of its children. */
export function groupMarks(children: readonly RunTask[], highlighted: ReadonlySet<string>, plan: ReadonlyMap<string, RerunPlan>): GroupMarks {
  const plans = new Map<RerunPlan, number>();
  let changed = 0;
  let copied = 0;
  for (const c of children) {
    if (highlighted.has(c.key)) changed++;
    if (c.copiedFrom) copied++;
    const p = plan.get(c.key);
    if (p) plans.set(p, (plans.get(p) ?? 0) + 1);
  }
  return { changed, copied, plans: (['COPY', 'RERUN', 'RUN', 'DROP'] as const).filter((p) => plans.has(p)).map((p) => ({ plan: p, count: plans.get(p) ?? 0 })) };
}

/** The marks as words, for labels and the card ("2 changed here, 3 copied, plan: 2 copy, 1 run again"). */
export function groupMarksText(m: GroupMarks): string {
  const parts: string[] = [];
  if (m.changed) parts.push(`${String(m.changed)} changed here`);
  if (m.copied) parts.push(`${String(m.copied)} copied`);
  if (m.plans.length) parts.push(`plan: ${m.plans.map((p) => `${String(p.count)} ${PLAN_WORD[p.plan]}`).join(', ')}`);
  return parts.join(', ');
}

/** One cell's label: key, state, then its marks. */
export function cellLabel(child: RunTask, stateLabel: string, changed: boolean, plan: RerunPlan | undefined): string {
  return [child.key, stateLabel, changed ? 'changed here' : '', child.copiedFrom ? 'copied from the source run' : '', plan ? `plan ${PLAN_WORD[plan]}` : '']
    .filter(Boolean)
    .join(', ');
}
