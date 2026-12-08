import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { render, screen, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router';
import { describe, expect, it } from 'vitest';
import { keys } from '../../api/queries';
import type { RunDetail, RunTask, TaskDetail } from '../../api/types';
import { afterExpansion, at, beforeExpansion } from '../../test/fanOutRun';
import { childItemPath, fanInOf, parentsOf } from './fanOutInfo';
import { TaskInspector } from './TaskInspector';

const NOW = Date.parse(at(5));

function renderInspector(run: RunDetail, task: RunTask, input: unknown = null) {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false, staleTime: Infinity } } });
  const detail: TaskDetail = { ...task, runId: run.id, input, output: null, attempts: [] };
  client.setQueryData(keys.task(task.id), detail);
  client.setQueryData(keys.workflowVersion(run.workflow.name, run.workflow.version), {
    id: 'w',
    name: run.workflow.name,
    version: run.workflow.version,
    createdAt: at(0),
    definition: {
      name: run.workflow.name,
      tasks: [
        { key: 'list', handler: 'echo' },
        { key: 'resize', handler: 'sleep', fanOut: { from: 'list', path: '$.items', maxItems: 50 }, input: { millis: '${item.millis}' } },
        { key: 'collect', handler: 'collect', dependsOn: ['resize'] },
      ],
    },
  });
  return render(
    <QueryClientProvider client={client}>
      <MemoryRouter>
        <TaskInspector run={run} task={task} now={NOW} onClose={() => undefined} />
      </MemoryRouter>
    </QueryClientProvider>,
  );
}

const find = (run: RunDetail, key: string) => {
  const task = run.tasks.find((t) => t.key === key);
  if (!task) throw new Error(`no ${key}`);
  return task;
};

describe('inspector for a fan-out child', () => {
  it('names the item index, where it came from, the rendered input and the template', () => {
    const run = afterExpansion(6);
    renderInspector(run, find(run, 'resize[3]'), { millis: 240 });
    const item = screen.getByTestId('fan-out-item');
    expect(item).toHaveTextContent('[3]');
    expect(item).toHaveTextContent('item 3 of 6, counted from 0');
    expect(item).toHaveTextContent('from the output of list at $.items[3]');
    expect(screen.getByText('Rendered input')).toBeInTheDocument();
    expect(screen.getByTestId('task-input')).toHaveTextContent('{ "millis": 240 }');
    expect(screen.getByText('Template')).toBeInTheDocument();
    expect(screen.getByText('{ "millis": "${item.millis}" }')).toBeInTheDocument();
  });
});

describe('inspector for a join', () => {
  it('waits for the source before the fan-out expands', () => {
    const run = beforeExpansion();
    renderInspector(run, find(run, 'collect'));
    expect(screen.getByTestId('fan-in')).toHaveTextContent('Waits for resize');
    expect(screen.queryByText('Waiting for its inputs')).not.toBeInTheDocument();
  });

  it('counts the children in and lists the fan-out once among its parents', () => {
    const base = afterExpansion(40);
    const run: RunDetail = {
      ...base,
      tasks: base.tasks.map((t) => (t.fanOut && t.fanOut.index < 30 ? { ...t, state: 'SUCCEEDED' as const } : t)),
    };
    const { container } = renderInspector(run, find(run, 'collect'));
    expect(screen.getByTestId('fan-in')).toHaveTextContent('30/40');
    expect(screen.getByTestId('fan-in')).toHaveTextContent('children of resize in so far');
    const deps = within(container.querySelector('dl') as HTMLElement);
    expect(deps.getByText('resize ×40')).toBeInTheDocument();
    expect(deps.queryByText('resize[0]')).not.toBeInTheDocument();
    expect(deps.getByText(/40 children of list/)).toBeInTheDocument();
  });

  it('says every output is in once all children succeeded', () => {
    const run = afterExpansion(12, 'SUCCEEDED');
    renderInspector(run, { ...find(run, 'collect'), state: 'READY' });
    expect(screen.getByTestId('fan-in')).toHaveTextContent('12/12');
    expect(screen.getByTestId('fan-in')).toHaveTextContent('outputs of resize in, handed over in index order');
  });
});

describe('fan-out info', () => {
  it('builds the item path', () => {
    expect(childItemPath('$.items', 3)).toBe('$.items[3]');
    expect(childItemPath('$', 0)).toBe('$[0]');
  });

  it('lists parents without structural edges and children one by one', () => {
    const run = afterExpansion(3);
    expect(parentsOf(run, 'collect', NOW).map((p) => p.label)).toEqual(['resize ×3']);
    expect(parentsOf(run, 'resize[1]', NOW).map((p) => p.label)).toEqual(['list']);
    expect(parentsOf(beforeExpansion(), 'collect', NOW).map((p) => p.label)).toEqual(['resize']);
    expect(fanInOf(run, 'publish')).toEqual([]);
  });
});
