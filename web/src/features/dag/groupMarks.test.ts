import { describe, expect, it } from 'vitest';
import type { RerunPlan } from '../../api/history';
import type { RunTask } from '../../api/types';
import { cellLabel, groupMarks, groupMarksText } from './groupMarks';

const child = (i: number, copied = false): RunTask =>
  ({ id: `c${String(i)}`, key: `resize[${String(i)}]`, state: 'SUCCEEDED', attempt: 1, copiedFrom: copied ? { runId: 's', taskId: `s${String(i)}` } : null }) as RunTask;

describe('fan-out group marks', () => {
  const children = Array.from({ length: 12 }, (_, i) => child(i, i < 3));

  it('counts changed, copied and planned children for the card and its label', () => {
    const plan = new Map<string, RerunPlan>([
      ['resize[0]', 'COPY'],
      ['resize[1]', 'COPY'],
      ['resize[5]', 'RUN'],
    ]);
    const marks = groupMarks(children, new Set(['resize[4]', 'resize[7]']), plan);
    expect(marks).toEqual({ changed: 2, copied: 3, plans: [{ plan: 'COPY', count: 2 }, { plan: 'RUN', count: 1 }] });
    expect(groupMarksText(marks)).toBe('2 changed here, 3 copied, plan: 2 copy, 1 run again');
    expect(groupMarksText(groupMarks(children.slice(5), new Set(), new Map()))).toBe('');
  });

  it('labels each cell with its marks', () => {
    expect(cellLabel(children[0] as RunTask, 'Succeeded', true, 'COPY')).toBe('resize[0], Succeeded, changed here, copied from the source run, plan copy');
    expect(cellLabel(children[9] as RunTask, 'Succeeded', false, undefined)).toBe('resize[9], Succeeded');
  });
});
