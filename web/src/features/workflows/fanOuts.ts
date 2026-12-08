import type { WorkflowDefinition } from '../../api/types';

export interface FanOutTemplate {
  key: string;
  from: string;
  path: string;
  maxItems: number | null;
  handler: string;
  maxAttempts: number | null;
  input: unknown;
  /** Tasks that list the fan-out in dependsOn. */
  joins: string[];
}

/** The fan-out entries of a definition, in definition order. */
export function fanOutTemplates(definition: WorkflowDefinition): FanOutTemplate[] {
  const tasks = Array.isArray(definition.tasks) ? definition.tasks : [];
  return tasks
    .filter((t) => t.fanOut && typeof t.fanOut === 'object' && typeof t.fanOut.from === 'string')
    .map((t) => ({
      key: t.key,
      from: t.fanOut?.from ?? '',
      path: typeof t.fanOut?.path === 'string' ? t.fanOut.path : '$',
      maxItems: typeof t.fanOut?.maxItems === 'number' ? t.fanOut.maxItems : null,
      handler: t.handler,
      maxAttempts: typeof t.maxAttempts === 'number' ? t.maxAttempts : null,
      input: t.input,
      joins: tasks.filter((o) => Array.isArray(o.dependsOn) && o.dependsOn.includes(t.key)).map((o) => o.key),
    }));
}
