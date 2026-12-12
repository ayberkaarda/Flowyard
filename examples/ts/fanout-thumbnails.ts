// examples/fanout-thumbnails.json, built with the SDK: one resize child per image, a join, a final step.
import { collect, echo, fanOut, index, item, sleep, task, text, workflow } from '@flowyard/sdk';

const millis = { harbour: 900, lighthouse: 1400, dunes: 700, ferry: 1800, market: 1100, station: 1300 };

const list = task('list', echo({
  items: Object.entries(millis).map(([name, ms]) => ({ name: `${name}.png`, millis: ms })),
}));

const resize = fanOut('resize', {
  from: list,
  path: '$.items',
  maxItems: 50,
  // item('millis') is the whole value, so each child gets a number; text`...` builds a string template.
  run: sleep({ millis: item('millis'), file: text`thumbs/${index()}-${item('name')}` }),
  maxAttempts: 3,
});

const join = task('collect', collect(), { dependsOn: [resize] });
const publish = task('publish', echo({ message: 'thumbnails published' }), { dependsOn: [join] });

export default workflow({ name: 'fanout-thumbnails', tasks: [list, resize, join, publish] });
