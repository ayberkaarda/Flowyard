// examples/fanout-wide-200.json, built with the SDK: 200 children of one fan-out, their durations computed.
import { collect, echo, fanOut, item, sleep, task, workflow } from '@flowyard/sdk';

const count = 200;
const items = Array.from({ length: count }, (_, i) => ({ millis: 200 + ((37 * i) % 600) }));

const list = task('list', echo({ items }));
const work = fanOut('work', { from: list, path: '$.items', maxItems: count, run: sleep({ millis: item('millis') }) });
const join = task('collect', collect(), { dependsOn: [work] });
const done = task('done', echo({ message: `${String(count)} tasks done` }), { dependsOn: [join] });

export default workflow({ name: 'fanout-wide-200', tasks: [list, work, join, done] });
