/**
 * The raw definition as `POST /workflows` takes it (docs/workflow-definition.md), written by hand to match
 * schema/workflow-definition.schema.json. `null` means absent for every optional member, as the API reads it.
 */
export interface WorkflowDefinitionJson {
  readonly $schema?: string;
  readonly name: string;
  readonly tasks: readonly TaskJson[];
  readonly scheduling?: SchedulingJson | null;
}

export interface TaskJson {
  readonly key: string;
  readonly handler: string;
  readonly dependsOn?: readonly string[] | null;
  readonly input?: unknown;
  readonly maxAttempts?: number | null;
  readonly idempotencyKey?: string | null;
  readonly backoffMillis?: number | null;
  readonly maxBackoffMillis?: number | null;
  readonly timeoutMillis?: number | null;
  readonly fanOut?: FanOutJson | null;
}

export interface FanOutJson {
  readonly from: string;
  readonly path?: string | null;
  readonly maxItems?: number | null;
}

export interface SchedulingJson {
  readonly tenant?: string | null;
  readonly priority?: number | null;
}
