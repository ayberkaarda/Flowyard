// examples/fanout-flaky.json, built with the SDK: children that fail at random and a join that waits for all.
import { collect, echo, failRandomly, fanOut, item, task, workflow } from '@flowyard/sdk';

const odds = [0.1, 0.6, 0.2, 0.7, 0.15, 0.5, 0.25, 0.4];

const list = task('list', echo({ items: odds.map((p, i) => ({ name: `part-${String(i)}`, p })) }));
const process = fanOut('process', {
  from: list,
  path: '$.items',
  maxItems: odds.length,
  run: failRandomly({ p: item('p'), part: item('name') }),
  maxAttempts: 2,
  backoffMillis: 500,
});
const merge = task('merge', collect(), { dependsOn: [process] });
const report = task('report', echo({ message: 'all parts merged' }), { dependsOn: [merge] });

export default workflow({ name: 'fanout-flaky', tasks: [list, process, merge, report] });
