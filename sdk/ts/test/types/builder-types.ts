// Type-level rules of the builder (ADR 0011, test 15): checked by `pnpm typecheck`, never run.
import type { WorkflowDefinitionJson } from '../../src/index.ts';
import { collect, echo, fanOut, item, sleep, task, workflow } from '../../src/index.ts';
import etl from '../../../../examples/etl-15.json' with { type: 'json' };
import flaky from '../../../../examples/fanout-flaky.json' with { type: 'json' };
import thumbnails from '../../../../examples/fanout-thumbnails.json' with { type: 'json' };
import wide from '../../../../examples/fanout-wide-200.json' with { type: 'json' };

const a = task('a', echo({ n: 1 }));
const f = fanOut('f', { from: a, run: sleep({ millis: item('ms') }) });

// A fan-out cannot take its items from another fan-out.
// @ts-expect-error from accepts ordinary tasks only
fanOut('g', { from: f, run: echo(null) });

// A fan-out has no dependsOn.
// @ts-expect-error dependsOn is not a fan-out option
fanOut('h', { from: a, run: echo(null), dependsOn: [a] });

// Placeholders belong to a fan-out's input.
// @ts-expect-error a placeholder in an ordinary task
task('b', echo({ x: item() }));

// sleep needs millis.
// @ts-expect-error millis is required
task('c', sleep({ seconds: 1 }));

task('d', collect(), { dependsOn: [f, a, 'a'] });
workflow({ name: 'w', tasks: [a, f] });

// Every committed example satisfies the hand-written raw types.
export const examples: readonly WorkflowDefinitionJson[] = [etl, flaky, thumbnails, wide];
