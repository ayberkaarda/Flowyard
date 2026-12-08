import type { TaskState } from '../../domain/taskState';

/** Minimal graph shape shared by the static demo and, later, GET /runs/{id}. */
export interface DagTask {
  key: string;
  handler: string;
  state: TaskState;
  attempt: number;
  maxAttempts: number;
}

export interface DagEdge {
  parent: string;
  child: string;
}

export interface DagGraph {
  tasks: DagTask[];
  edges: DagEdge[];
}
