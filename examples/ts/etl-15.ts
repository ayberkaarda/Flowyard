// The 15-task nightly ETL of examples/etl-15.json, built with the SDK. `flowyard compile examples/ts/etl-15.ts`
// prints the same definition, so it registers as the same version.
import { echo, failRandomly, sleep, task, workflow } from '@flowyard/sdk';

const extractOrders = task('extract-orders', sleep({ millis: 500 }), { maxAttempts: 5 });
const extractCustomers = task('extract-customers', sleep({ millis: 400 }));
const extractProducts = task('extract-products', sleep({ millis: 300 }));

const validate = (what: string, extract: typeof extractOrders) =>
  task(`validate-${what}`, echo({ message: `${what} schema ok` }), { dependsOn: [extract] });
const validateOrders = validate('orders', extractOrders);
const validateCustomers = validate('customers', extractCustomers);
const validateProducts = validate('products', extractProducts);

const cleanOrders = task('clean-orders', sleep({ millis: 250 }), { dependsOn: [validateOrders] });
const dedupeCustomers = task('dedupe-customers', failRandomly({ p: 0.2 }),
  { dependsOn: [validateCustomers], maxAttempts: 4 });
const join = task('join-orders-customers', sleep({ millis: 500 }), { dependsOn: [cleanOrders, dedupeCustomers] });
const enrich = task('enrich-products', sleep({ millis: 300 }), { dependsOn: [validateProducts, join] });
const daily = task('aggregate-daily', sleep({ millis: 350 }), { dependsOn: [join, enrich] });
const byRegion = task('aggregate-by-region', sleep({ millis: 350 }), { dependsOn: [join] });
const load = task('load-warehouse', failRandomly({ p: 0.1 }), {
  dependsOn: [daily, byRegion],
  idempotencyKey: '{workflow}:{runId}:{taskKey}',
});
const refresh = task('refresh-dashboard', sleep({ millis: 200 }), { dependsOn: [load] });
const notify = task('notify', echo({ message: 'nightly ETL finished' }), { dependsOn: [refresh] });

export default workflow({
  name: 'etl-nightly',
  tasks: [extractOrders, extractCustomers, extractProducts, validateOrders, validateCustomers, validateProducts,
    cleanOrders, dedupeCustomers, join, enrich, daily, byRegion, load, refresh, notify],
});
