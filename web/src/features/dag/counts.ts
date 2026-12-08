import type { TaskState } from '../../domain/taskState';
import type { DagGraph } from './types';

export function countByState(graph: DagGraph): Partial<Record<TaskState, number>> {
  const counts: Partial<Record<TaskState, number>> = {};
  for (const task of graph.tasks) {
    counts[task.state] = (counts[task.state] ?? 0) + 1;
  }
  return counts;
}
