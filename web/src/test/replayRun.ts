/**
 * The thumbnails example as a recorded history (ADR 0009 wire format): list fans out to three
 * resize children, resize[1] fails once (HANDLER_ERROR) and is retried, collect and publish join.
 */
export const RUN = '6f0c1a00-0000-4000-8000-000000000001';
const T0 = Date.parse('2026-12-09T10:15:30.120Z');
const at = (ms: number) => new Date(T0 + ms).toISOString();

const ids: Record<string, string> = {
  list: 'a1', 'resize[0]': 'b0', 'resize[1]': 'b1', 'resize[2]': 'b2', collect: 'c1', publish: 'd1',
};

type Raw = Record<string, unknown>;

function task(key: string, state: string, previousState: string, attempt: number, extra: Raw = {}): Raw {
  return {
    kind: 'TASK_STATE',
    taskId: ids[key],
    taskKey: key,
    cause: null,
    data: {
      state,
      previousState,
      attempt,
      workerId: null,
      error: null,
      errorTruncated: false,
      leaseUntil: null,
      availableAt: null,
      attemptEnded: null,
      ...extra,
    },
  };
}

const ended = (attempt: number, workerId: string, outcome: string, failure: string | null = null) => ({ attemptEnded: { attempt, workerId, outcome, failure } });

/** Transactions in order; each inner list is one transaction. */
export const TXS: Raw[][] = [
  [
    {
      kind: 'RUN_CREATED',
      taskId: null,
      taskKey: null,
      cause: null,
      data: {
        state: 'RUNNING',
        workflow: { id: 'w1', name: 'thumbnails', version: 1 },
        params: { bucket: 'in' },
        origin: { kind: 'API' },
        tasks: [
          { taskId: 'a1', key: 'list', state: 'READY', fanOut: null, copiedFromTaskId: null },
          { taskId: 'c1', key: 'collect', state: 'PENDING', fanOut: null, copiedFromTaskId: null },
          { taskId: 'd1', key: 'publish', state: 'PENDING', fanOut: null, copiedFromTaskId: null },
        ],
      },
    },
  ],
  [task('list', 'RUNNING', 'READY', 1, { workerId: 'worker-1', leaseUntil: at(30_180) })],
  [
    task('list', 'SUCCEEDED', 'RUNNING', 1, { workerId: 'worker-1', ...ended(1, 'worker-1', 'SUCCEEDED') }),
    {
      kind: 'FAN_OUT_EXPANDED',
      taskId: null,
      taskKey: null,
      cause: null,
      data: {
        fanOut: 'resize',
        count: 3,
        tasks: [
          { taskId: 'b0', key: 'resize[0]', index: 0 },
          { taskId: 'b1', key: 'resize[1]', index: 1 },
          { taskId: 'b2', key: 'resize[2]', index: 2 },
        ],
      },
    },
  ],
  [task('resize[0]', 'RUNNING', 'READY', 1, { workerId: 'worker-1' })],
  [task('resize[1]', 'RUNNING', 'READY', 1, { workerId: 'worker-2' })],
  [task('resize[2]', 'RUNNING', 'READY', 1, { workerId: 'worker-3' })],
  [task('resize[0]', 'SUCCEEDED', 'RUNNING', 1, { workerId: 'worker-1', ...ended(1, 'worker-1', 'SUCCEEDED') })],
  [
    task('resize[1]', 'READY', 'RUNNING', 1, {
      error: 'ValueError: image 7f3a.png has zero width',
      availableAt: at(2_720),
      ...ended(1, 'worker-2', 'RETRY', 'HANDLER_ERROR'),
    }),
  ],
  [task('resize[2]', 'SUCCEEDED', 'RUNNING', 1, { workerId: 'worker-3', ...ended(1, 'worker-3', 'SUCCEEDED') })],
  [task('resize[1]', 'RUNNING', 'READY', 2, { workerId: 'worker-1', error: 'ValueError: image 7f3a.png has zero width' })],
  [
    task('resize[1]', 'SUCCEEDED', 'RUNNING', 2, { workerId: 'worker-1', error: 'ValueError: image 7f3a.png has zero width', ...ended(2, 'worker-1', 'SUCCEEDED') }),
    task('collect', 'READY', 'PENDING', 0),
  ],
  [task('collect', 'RUNNING', 'READY', 1, { workerId: 'worker-2' })],
  [task('collect', 'SUCCEEDED', 'RUNNING', 1, { workerId: 'worker-2', ...ended(1, 'worker-2', 'SUCCEEDED') }), task('publish', 'READY', 'PENDING', 0)],
  [task('publish', 'RUNNING', 'READY', 1, { workerId: 'worker-3' })],
  [
    task('publish', 'SUCCEEDED', 'RUNNING', 1, { workerId: 'worker-3', ...ended(1, 'worker-3', 'SUCCEEDED') }),
    { kind: 'RUN_STATE', taskId: null, taskKey: null, cause: null, data: { state: 'SUCCEEDED', previousState: 'RUNNING' } },
  ],
];

/** Every entry with seq, tx, txEnd and ts filled in. */
export function entries(txs: Raw[][] = TXS): Raw[] {
  const out: Raw[] = [];
  let seq = 0;
  txs.forEach((tx, i) => {
    tx.forEach((e, j) => {
      seq += 1;
      out.push({ ...e, seq, tx: i + 1, txEnd: j === tx.length - 1, ts: at(i * 240) });
    });
  });
  return out;
}

export interface PageOptions {
  afterSeq?: number;
  limit?: number;
  complete?: boolean;
  all?: Raw[];
  firstSeq?: number;
  recorded?: boolean;
}

/** A history page as the API answers it, cut from `all` after `afterSeq`. */
export function page({ afterSeq = 0, limit = 500, complete = true, all = entries(), firstSeq = 1, recorded = true }: PageOptions = {}): Raw {
  const lastSeq = all.length === 0 ? 0 : (all[all.length - 1] as { seq: number }).seq;
  const lastTx = all.length === 0 ? 0 : (all[all.length - 1] as { tx: number }).tx;
  const gap = afterSeq < firstSeq - 1;
  const from = gap ? firstSeq - 1 : afterSeq;
  const picked = all.filter((e) => (e as { seq: number }).seq > from).slice(0, limit);
  const lastPicked = picked[picked.length - 1] as { seq: number } | undefined;
  const nextAfterSeq = lastPicked ? lastPicked.seq : Math.max(afterSeq, firstSeq - 1);
  const hasMore = all.some((e) => (e as { seq: number }).seq > nextAfterSeq);
  return {
    runId: RUN,
    recorded,
    replayable: recorded && firstSeq === 1 && lastSeq >= 1,
    runState: complete ? 'SUCCEEDED' : 'RUNNING',
    live: !complete,
    caughtUp: true,
    complete: complete && !hasMore,
    firstSeq,
    lastSeq,
    lastTx,
    truncatedAfterSeq: null,
    droppedCount: 0,
    prunedAt: null,
    entries: recorded ? picked : [],
    nextAfterSeq,
    hasMore,
    gap,
  };
}

/** GET /runs/{id} of the finished example. */
export function runBody(overrides: Raw = {}): Raw {
  const t = (key: string, state: string, attempt: number, extra: Raw = {}) => ({ id: ids[key], key, handler: 'h', state, attempt, maxAttempts: 3, ...extra });
  return {
    id: RUN,
    workflow: { id: 'w1', name: 'thumbnails', version: 1 },
    state: 'SUCCEEDED',
    params: { bucket: 'in' },
    createdAt: at(0),
    finishedAt: at(14 * 240),
    tasks: [
      t('list', 'SUCCEEDED', 1),
      t('resize[0]', 'SUCCEEDED', 1, { fanOut: { key: 'resize', index: 0 } }),
      t('resize[1]', 'SUCCEEDED', 2, { fanOut: { key: 'resize', index: 1 } }),
      t('resize[2]', 'SUCCEEDED', 1, { fanOut: { key: 'resize', index: 2 } }),
      t('collect', 'SUCCEEDED', 1),
      t('publish', 'SUCCEEDED', 1),
    ],
    edges: [
      { parent: 'list', child: 'collect', fanOut: 'resize' },
      { parent: 'list', child: 'resize[0]' },
      { parent: 'list', child: 'resize[1]' },
      { parent: 'list', child: 'resize[2]' },
      { parent: 'resize[0]', child: 'collect' },
      { parent: 'resize[1]', child: 'collect' },
      { parent: 'resize[2]', child: 'collect' },
      { parent: 'collect', child: 'publish' },
    ],
    fanOuts: [{ key: 'resize', from: 'list', path: '$.items', handler: 'sleep', maxAttempts: 3, maxItems: 50, joins: ['collect'], expanded: true, count: 3 }],
    history: { recorded: true, replayable: true, firstSeq: 1, lastSeq: 19, lastTx: 15, truncatedAfterSeq: null },
    rerun: null,
    reruns: [],
    ...overrides,
  };
}

/** A long history: run created, then `n - 1` one-entry transactions flipping `list` between READY and RUNNING. */
export function longTxs(n: number): Raw[][] {
  const out: Raw[][] = [TXS[0] ?? []];
  for (let i = 1; i < n; i++) {
    const running = i % 2 === 1;
    out.push([task('list', running ? 'RUNNING' : 'READY', running ? 'READY' : 'RUNNING', Math.ceil(i / 2), { workerId: running ? 'worker-1' : null })]);
  }
  return out;
}
