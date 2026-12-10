import { describe, expect, it } from 'vitest';
import { toRerunPreview } from '../../api/history';
import { groupPlan, isAtRest, notAtRestReason, paramsText, planByKey, readParams } from './plan';

const preview = toRerunPreview({
  sourceRunId: 's',
  sourceState: 'FAILED',
  allowed: true,
  reason: null,
  fromTask: { taskId: 'c1', key: 'collect', fanOut: null },
  workflow: { id: 'w', name: 'thumbnails', version: 1, latestVersion: 2 },
  paramsNote: "outputs of copied tasks were computed with the source run's params",
  counts: { COPY: 3, RERUN: 2, RUN: 1, DROP: 0 },
  size: { tasks: 6, edges: 5, maxRunTasks: 10000, maxEdges: 50000 },
  tasks: [
    { key: 'list', sourceTaskId: 'a1', sourceState: 'SUCCEEDED', plan: 'COPY', initialState: 'SUCCEEDED' },
    { key: 'resize[0]', sourceTaskId: 'b1', sourceState: 'SUCCEEDED', plan: 'COPY', initialState: 'SUCCEEDED' },
    { key: 'resize[1]', sourceTaskId: 'b2', sourceState: 'DEAD', plan: 'RUN', initialState: 'READY' },
    { key: 'resize[2]', sourceTaskId: 'b3', sourceState: 'SUCCEEDED', plan: 'COPY', initialState: 'SUCCEEDED' },
    { key: 'collect', sourceTaskId: 'c1', sourceState: 'UPSTREAM_FAILED', plan: 'RERUN', initialState: 'PENDING' },
    { key: 'publish', sourceTaskId: 'd1', sourceState: 'UPSTREAM_FAILED', plan: 'RERUN', initialState: 'PENDING' },
    { key: 'bogus', sourceTaskId: 'x', sourceState: 'PENDING', plan: 'NOPE', initialState: null },
  ],
});

describe('re-run preview', () => {
  it('groups tasks by plan in the order copy, re-run, run, drop, keeping empty groups', () => {
    const groups = groupPlan(preview);
    expect(groups.map((g) => [g.plan, g.tasks.map((t) => t.key)])).toEqual([
      ['COPY', ['list', 'resize[0]', 'resize[2]']],
      ['RERUN', ['collect', 'publish']],
      ['RUN', ['resize[1]']],
      ['DROP', []],
    ]);
    expect(groups[0]?.note).toBe('output reused');
    expect(planByKey(preview).get('resize[1]')).toBe('RUN');
    expect(preview.workflow.latestVersion).toBe(2);
  });

  it('drops rows with an unknown plan', () => {
    expect(preview.tasks.map((t) => t.key)).not.toContain('bogus');
  });
});

describe('at rest', () => {
  const t = (state: string) => ({ state }) as never;
  it('is at rest only when ended and nothing can move', () => {
    expect(isAtRest({ state: 'FAILED', tasks: [t('DEAD'), t('UPSTREAM_FAILED')] })).toBe(true);
    expect(isAtRest({ state: 'FAILED', tasks: [t('DEAD'), t('RUNNING')] })).toBe(false);
    expect(isAtRest({ state: 'RUNNING', tasks: [] })).toBe(false);
  });

  it('says why the action is disabled', () => {
    expect(notAtRestReason({ state: 'FAILED', tasks: [t('DEAD'), t('RUNNING'), t('RUNNING')] })).toBe('2 tasks of this failed run are still running.');
    expect(notAtRestReason({ state: 'FAILED', tasks: [t('READY')] })).toBe('1 task of this failed run is still waiting to run.');
    expect(notAtRestReason({ state: 'RUNNING', tasks: [] })).toMatch(/still going/);
    expect(notAtRestReason({ state: 'SUCCEEDED', tasks: [t('SUCCEEDED')] })).toBeNull();
  });
});

describe('params editor', () => {
  it('sends nothing for the prefilled text, the exact text of an object for anything else', () => {
    const initial = paramsText({ bucket: 'in' });
    expect(readParams(initial, initial)).toEqual({ ok: true, paramsText: undefined });
    expect(readParams(' {"n": 9007199254740993} ', initial)).toEqual({ ok: true, paramsText: '{"n": 9007199254740993}' });
    expect(readParams('[1]', initial)).toEqual({ ok: false, error: 'Params must be a JSON object.' });
    expect(readParams('{', initial).ok).toBe(false);
  });
});
