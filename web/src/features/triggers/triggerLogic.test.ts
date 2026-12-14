import { QueryClient, QueryObserver } from '@tanstack/react-query';
import { describe, expect, it, vi } from 'vitest';
import { ApiError } from '../../api/client';
import { triggerKeys } from '../../api/triggerQueries';
import { toTrigger, toTriggerList, type Trigger, type TriggerList } from '../../api/triggers';
import { createDispatcher } from '../../events/dispatch';
import { EVENT_NAMES, parseEvent, type TriggerFired } from '../../events/eventTypes';
import { arrivedRecently } from './arrivals';
import { cronInWords } from './cronWords';
import { checkForm, emptyForm, errorsFromApi, fieldOf, formFromTrigger, schedulingChanges } from './form';
import { liveFiringsFor, mergeLive, rememberLiveFiring } from './liveFirings';
import { intervalWords, localNote, needsSeconds, relative, untilClock, zoneDay, zoneDayTime, zoneHasClockChanges, zoneTime } from './time';
import { applyFired, flattenFirings, prependFiring, webhooksAvailability, type FiringPages } from './triggerView';

const ID = '3b9e2f4a-6c1d-4e8f-9a7b-0c5d1e2f3a4b';

// The golden payloads of ADR 0008, "Events".
const FIRED = JSON.stringify({
  triggerId: ID,
  triggerName: 'nightly-etl',
  kind: 'CRON',
  firingId: 812,
  source: 'SCHEDULE',
  scheduledFor: '2026-12-09T23:00:00.000Z',
  outcome: 'STARTED',
  reason: null,
  runId: '6f0c1a2b-0000-4000-8000-000000000001',
  missedCount: null,
  missedCountCapped: false,
  leaderEpoch: 7,
  nextFireAt: '2026-12-10T23:00:00.000Z',
  ts: '2026-12-09T23:00:00.412Z',
});
const CHANGED = JSON.stringify({
  triggerId: ID,
  name: 'nightly-etl',
  kind: 'CRON',
  change: 'paused',
  enabled: false,
  nextFireAt: '2026-12-10T23:00:00.000Z',
  ts: '2026-12-09T10:15:30.123Z',
});

function cronTrigger(over: Record<string, unknown> = {}): Trigger {
  return toTrigger({
    id: ID,
    name: 'nightly-etl',
    kind: 'CRON',
    enabled: true,
    description: "Load yesterday's orders",
    workflow: { name: 'etl', version: null },
    params: { region: 'eu' },
    cron: {
      expression: '0 2 * * *',
      normalized: '0 0 2 * * *',
      timezone: 'Europe/Istanbul',
      missedRunPolicy: 'RUN_ONCE',
      catchUpLimit: 10,
      nextFireAt: '2026-12-09T23:00:00.000Z',
    },
    webhook: null,
    lastFiring: { id: 811, source: 'SCHEDULE', scheduledFor: '2026-12-08T23:00:00.000Z', firedAt: '2026-12-08T23:00:00.300Z', outcome: 'STARTED', reason: null, runId: 'r-811', missedCount: null, leaderEpoch: 7 },
    createdAt: '2026-12-01T09:00:00.000Z',
    updatedAt: '2026-12-01T09:00:00.000Z',
    upcoming: ['2026-12-09T23:00:00.000Z', '2026-12-10T23:00:00.000Z', '2026-12-11T23:00:00.000Z', '2026-12-12T23:00:00.000Z', '2026-12-13T23:00:00.000Z'],
    ...over,
  });
}

function fired(): TriggerFired {
  const e = parseEvent('trigger.fired', FIRED);
  if (e?.type !== 'trigger.fired') throw new Error('not parsed');
  return e;
}

describe('trigger events', () => {
  it('are listened for', () => {
    expect(EVENT_NAMES).toContain('trigger.fired');
    expect(EVENT_NAMES).toContain('trigger.changed');
  });

  it('parses trigger.fired into a complete firing row', () => {
    const e = fired();
    expect(e).toMatchObject({ triggerId: ID, triggerName: 'nightly-etl', kind: 'CRON', nextFireAt: '2026-12-10T23:00:00.000Z' });
    expect(e.firing).toEqual({
      id: 812,
      triggerId: ID,
      source: 'SCHEDULE',
      scheduledFor: '2026-12-09T23:00:00.000Z',
      firedAt: '2026-12-09T23:00:00.412Z',
      outcome: 'STARTED',
      reason: null,
      runId: '6f0c1a2b-0000-4000-8000-000000000001',
      missedCount: null,
      missedCountCapped: false,
      leaderEpoch: 7,
    });
  });

  it('parses trigger.changed and refuses unknown changes or kinds', () => {
    expect(parseEvent('trigger.changed', CHANGED)).toEqual({
      type: 'trigger.changed',
      triggerId: ID,
      name: 'nightly-etl',
      kind: 'CRON',
      change: 'paused',
      enabled: false,
      nextFireAt: '2026-12-10T23:00:00.000Z',
      ts: '2026-12-09T10:15:30.123Z',
    });
    expect(parseEvent('trigger.changed', CHANGED.replace('"paused"', '"exploded"'))).toBeNull();
    expect(parseEvent('trigger.fired', FIRED.replace('"CRON"', '"EMAIL"'))).toBeNull();
    expect(parseEvent('trigger.fired', FIRED.replace('"STARTED"', '"MAYBE"'))).toBeNull();
  });
});

describe('trigger caches follow the stream', () => {
  function setup() {
    const client = new QueryClient({ defaultOptions: { queries: { retry: false, staleTime: Infinity } } });
    const list: TriggerList = { items: [cronTrigger()], webhooksAvailable: null };
    client.setQueryData(triggerKeys.list, list);
    client.setQueryData(triggerKeys.detail(ID), cronTrigger());
    const first = cronTrigger().lastFiring;
    if (!first) throw new Error('fixture has a last firing');
    const history: FiringPages = { pages: [{ items: [first], nextBeforeId: null }], pageParams: [null] };
    client.setQueryData(triggerKeys.firings(ID), history);
    const invalidate = vi.spyOn(client, 'invalidateQueries');
    return { client, invalidate, dispatcher: createDispatcher(client) };
  }

  it('updates the list row in place from trigger.fired, without a refetch', () => {
    const { client, invalidate, dispatcher } = setup();
    dispatcher.dispatch(fired());
    const row = client.getQueryData<TriggerList>(triggerKeys.list)?.items[0];
    expect(row?.lastFiring?.id).toBe(812);
    expect(row?.cron?.nextFireAt).toBe('2026-12-10T23:00:00.000Z');
    expect(invalidate).not.toHaveBeenCalledWith({ queryKey: triggerKeys.list });
    expect(arrivedRecently(812, Date.now())).toBe(true);
    dispatcher.dispose();
  });

  it('builds the history row from the event alone, once', () => {
    const { client, invalidate, dispatcher } = setup();
    dispatcher.dispatch(fired());
    dispatcher.dispatch(fired());
    const rows = flattenFirings(client.getQueryData<FiringPages>(triggerKeys.firings(ID)));
    expect(rows.map((f) => f.id)).toEqual([812, 811]);
    expect(rows[0]?.leaderEpoch).toBe(7);
    expect(invalidate).not.toHaveBeenCalledWith({ queryKey: triggerKeys.firings(ID) });
    dispatcher.dispose();
  });

  it('drops the slot that fired from the upcoming list and reads the detail again to refill it', () => {
    const { client, invalidate, dispatcher } = setup();
    dispatcher.dispatch(fired());
    const detail = client.getQueryData<Trigger>(triggerKeys.detail(ID));
    expect(detail?.upcoming[0]).toBe('2026-12-10T23:00:00.000Z');
    expect(detail?.upcoming).toHaveLength(4);
    expect(invalidate).toHaveBeenCalledWith({ queryKey: triggerKeys.detail(ID) });
    dispatcher.dispose();
  });

  it('reads the detail once for a firing that uses up a slot', async () => {
    vi.useFakeTimers();
    const { client, dispatcher } = setup();
    let reads = 0;
    const stop = new QueryObserver(client, {
      queryKey: triggerKeys.detail(ID),
      queryFn: () => {
        reads++;
        return new Promise<Trigger>((resolve) => setTimeout(() => {
          resolve(cronTrigger());
        }, 20));
      },
    }).subscribe(() => undefined);
    expect(reads).toBe(0);
    dispatcher.dispatch(fired());
    await vi.advanceTimersByTimeAsync(5000);
    expect(reads).toBe(1);
    stop();
    dispatcher.dispose();
    vi.useRealTimers();
  });

  it('refetches the list for a firing of a trigger it does not hold', () => {
    const { invalidate, dispatcher } = setup();
    dispatcher.dispatch({ ...fired(), triggerId: 'other' });
    expect(invalidate).toHaveBeenCalledWith({ queryKey: triggerKeys.list });
    dispatcher.dispose();
  });

  it('refetches the list on trigger.changed, and marks a deleted trigger', () => {
    const { client, invalidate, dispatcher } = setup();
    const paused = parseEvent('trigger.changed', CHANGED);
    if (!paused) throw new Error('not parsed');
    dispatcher.dispatch(paused);
    expect(invalidate).toHaveBeenCalledWith({ queryKey: triggerKeys.list });
    expect(invalidate).toHaveBeenCalledWith({ queryKey: triggerKeys.detail(ID) });

    const deleted = parseEvent('trigger.changed', CHANGED.replace('"paused"', '"deleted"'));
    if (!deleted) throw new Error('not parsed');
    dispatcher.dispatch(deleted);
    expect(client.getQueryData(triggerKeys.deleted(ID))).toBe(true);
    expect(client.getQueryData<TriggerList>(triggerKeys.list)?.items).toHaveLength(0);
    dispatcher.dispose();
  });

  it('keeps a newer last firing when an older event arrives late', () => {
    const t = applyFired(cronTrigger({ lastFiring: { id: 900, source: 'MANUAL', firedAt: '2026-12-10T00:00:00.000Z', outcome: 'STARTED', runId: 'x' } }), fired());
    expect(t.lastFiring?.id).toBe(900);
  });

  it('prepends into an empty first page and keeps newest first', () => {
    const data: FiringPages = { pages: [{ items: [], nextBeforeId: null }], pageParams: [null] };
    const next = prependFiring(prependFiring(data, { ...fired().firing, id: 5 }), { ...fired().firing, id: 9 });
    expect(next.pages[0]?.items.map((f) => f.id)).toEqual([9, 5]);
  });
});

describe('webhook availability', () => {
  const hook = (available: boolean) => ({ id: `h${String(available)}`, name: 'on-push', kind: 'WEBHOOK', workflow: { name: 'build' }, webhook: { path: '/hooks/x', available } });
  it('comes from the API flag, the listed webhooks, or a refused creation', () => {
    expect(webhooksAvailability(toTriggerList({ items: [] }), false)).toBeNull();
    expect(webhooksAvailability(toTriggerList({ items: [], webhooksAvailable: false }), false)).toBe(false);
    expect(webhooksAvailability(toTriggerList({ items: [hook(false)] }), false)).toBe(false);
    expect(webhooksAvailability(toTriggerList({ items: [hook(true)] }), false)).toBe(true);
    expect(webhooksAvailability(toTriggerList({ items: [hook(true)] }), true)).toBe(false);
  });
});

describe('cron in words', () => {
  it.each([
    ['0 2 * * *', 'Every day at 02:00'],
    ['0 0 2 * * *', 'Every day at 02:00'],
    ['15 * * * *', 'Every hour at :15'],
    ['*/5 * * * *', 'Every 5 minutes'],
    ['*/10 * * * * *', 'Every 10 seconds'],
    ['30 8 * * MON', 'Mondays at 08:30'],
    ['0 9 * * MON-FRI', 'Weekdays at 09:00'],
    ['0 9 * * 1,3,5', 'Mon, Wed and Fri at 09:00'],
    ['0 0 1 * *', 'Monthly on the 1st at 00:00'],
    ['0 6 22 * *', 'Monthly on the 22nd at 06:00'],
    ['0 0 1 1 *', 'Every year on 1 Jan at 00:00'],
    ['@daily', 'Every day at 00:00'],
    ['@hourly', 'Every hour at :00'],
    ['0 8,20 * * *', 'Every day at 08:00 and 20:00'],
    ['0 0 */6 * * *', 'Every 6 hours at :00'],
  ])('%s reads as "%s"', (expr, words) => {
    expect(cronInWords(expr)).toBe(words);
  });

  it('gives up on shapes it cannot say simply', () => {
    expect(cronInWords('0 0 1-5 2 * *')).toBeNull();
    expect(cronInWords('nonsense')).toBeNull();
  });
});

describe('trigger times', () => {
  const at = '2026-12-09T23:00:00.000Z';
  it('shows a slot in the trigger zone and the browser zone', () => {
    expect(zoneTime(at, 'Europe/Istanbul')).toBe('02:00');
    expect(zoneTime(at, 'Europe/Berlin')).toBe('00:00');
    expect(zoneDay(at, 'Europe/Istanbul')).toBe('Thu 10 Dec');
    expect(zoneDayTime(at, 'UTC')).toBe('9 Dec, 23:00');
  });

  it('says how far away a time is', () => {
    const now = Date.parse('2026-12-09T10:15:00.000Z');
    expect(relative(at, now)).toBe('in 12 h 45 min');
    expect(relative('2026-12-13T10:15:00.000Z', now)).toBe('in 4 days');
    expect(relative('2026-12-09T10:10:00.000Z', now)).toBe('5 min ago');
    expect(untilClock(Date.parse(at) - now)).toBe('12:45');
    expect(intervalWords(86_400)).toBe('24 h');
    expect(intervalWords(10)).toBe('10 s');
    expect(intervalWords(900)).toBe('15 min');
  });

  it('knows which zones change their clocks', () => {
    expect(zoneHasClockChanges('Europe/Berlin', 2026)).toBe(true);
    expect(zoneHasClockChanges('Europe/Istanbul', 2026)).toBe(false);
    expect(zoneHasClockChanges('UTC', 2026)).toBe(false);
  });
});

describe('the trigger form', () => {
  it('turns a cron form into the contract input', () => {
    const state = { ...emptyForm('Europe/Berlin', 'report'), name: 'daily-report', expression: '30 2 * * *', params: '{ "region": "eu" }' };
    const { errors, input } = checkForm(state);
    expect(errors).toEqual({});
    expect(input).toEqual({
      name: 'daily-report',
      kind: 'CRON',
      enabled: true,
      description: null,
      workflow: { name: 'report', version: null },
      params: { region: 'eu' },
      tenant: null,
      priority: null,
      cron: { expression: '30 2 * * *', timezone: 'Europe/Berlin', missedRunPolicy: 'RUN_ONCE', catchUpLimit: 10 },
    });
  });

  it('sends a tenant and priority override, or null for the definition\'s, and checks them first', () => {
    const base = { ...emptyForm('UTC', 'report'), name: 'daily-report', expression: '0 2 * * *' };
    expect(checkForm({ ...base, tenant: ' reporting ', priority: '9' }).input).toMatchObject({ tenant: 'reporting', priority: 9 });
    expect(checkForm({ ...base, tenant: '', priority: '' }).input).toMatchObject({ tenant: null, priority: null });
    expect(checkForm({ ...base, tenant: '-bad' }).errors.tenant).toMatch(/Letters, digits/);
    expect(checkForm({ ...base, priority: '12' }).errors.priority).toMatch(/0 to 9/);
    expect(fieldOf('tenant: must match [A-Za-z0-9]')).toBe('tenant');
    expect(fieldOf('priority: must be between 0 and 9')).toBe('priority');
    expect(fieldOf('a webhook mapping must not target tenant')).toBe('mappings');
  });

  it('turns a webhook form into the contract input', () => {
    const state = {
      ...emptyForm('UTC', 'build'),
      kind: 'WEBHOOK' as const,
      name: 'on-push',
      mappings: [
        { param: 'ref', pointer: '/ref' },
        { param: '', pointer: '' },
      ],
    };
    expect(checkForm(state).input).toMatchObject({
      kind: 'WEBHOOK',
      webhook: { bodyParam: 'payload', mappings: { ref: '/ref' }, rateLimitPerMinute: 60 },
    });
    expect(checkForm(state).input?.cron).toBeUndefined();
  });

  it('refuses what the API would refuse, at the field', () => {
    const bad = {
      ...emptyForm('UTC'),
      name: 'Nightly ETL',
      params: '[1, 2]',
      policy: 'RUN_ALL' as const,
      catchUpLimit: '500',
    };
    const { errors, input } = checkForm(bad);
    expect(input).toBeNull();
    expect(Object.keys(errors).sort()).toEqual(['catchUpLimit', 'expression', 'name', 'params', 'workflow']);
    const hook = { ...emptyForm('UTC', 'build'), kind: 'WEBHOOK' as const, name: 'h', rateLimit: '0', mappings: [{ param: 'ref', pointer: 'ref' }] };
    const hookErrors = checkForm(hook).errors;
    expect(hookErrors.rateLimit).toBeDefined();
    expect(hookErrors.mappings).toContain('start with /');
  });

  it('places API refusals at their field', () => {
    const problem = (status: number, detail: string) => new ApiError(status, { detail, violations: [] }, 'application/problem+json');
    expect(errorsFromApi(problem(400, 'cron.expression: fires too often: 00:00:00 -> 00:00:05 is 5 s')).fields.expression).toContain('5 s');
    expect(errorsFromApi(problem(400, 'cron.catchUpLimit must be between 1 and 100')).fields.catchUpLimit).toBeDefined();
    expect(errorsFromApi(problem(400, "workflow 'etl' not found")).fields.workflow).toBeDefined();
    expect(errorsFromApi(problem(409, "trigger name 'nightly-etl' is taken")).fields.name).toBeDefined();
    const off = errorsFromApi(problem(400, 'webhook triggers need operator authentication and FLOWYARD_TRIGGERS_SECRET_KEY'));
    expect(off.webhooksOff).toBe(true);
    expect(off.fields.kind).toBeDefined();
    expect(errorsFromApi(problem(409, 'at most 1000 triggers')).general).toBe('at most 1000 triggers');
  });

  it('names the edits that move the next fire time', () => {
    const t = cronTrigger();
    const form = formFromTrigger(t, 'UTC');
    expect(schedulingChanges(t, form)).toEqual([]);
    expect(schedulingChanges(t, { ...form, name: 'renamed', policy: 'SKIP', params: '{}' })).toEqual([]);
    expect(schedulingChanges(t, { ...form, expression: '0 3 * * *', timezone: 'UTC' })).toEqual(['expression', 'time zone']);
  });
});

describe('review fixes: pure folds and helpers', () => {
  it('treats a replay of the same firing id as already applied', () => {
    const once = applyFired(cronTrigger(), fired());
    // A resume moved the cursor after that firing; the same event again must not restore the old one.
    const resumed: Trigger = { ...once, updatedAt: '2026-12-10T08:00:00.000Z', cron: once.cron && { ...once.cron, nextFireAt: '2026-12-11T23:00:00.000Z' } };
    expect(applyFired(resumed, fired())).toBe(resumed);
  });

  it('takes a newer firing but not its cursor when the schedule changed after it fired', () => {
    const edited = cronTrigger({ updatedAt: '2026-12-10T08:00:00.000Z', upcoming: ['2026-12-11T00:00:00.000Z'] });
    const next = applyFired(edited, fired());
    expect(next.lastFiring?.id).toBe(812);
    expect(next.cron?.nextFireAt).toBe(edited.cron?.nextFireAt);
    expect(next.upcoming).toEqual(edited.upcoming);
  });

  it('merges live rows into a first page without moving its cursor', () => {
    const page = { items: [{ ...fired().firing, id: 800 }, { ...fired().firing, id: 751 }], nextBeforeId: 750 };
    const merged = mergeLive(page, [{ ...fired().firing, id: 900 }, { ...fired().firing, id: 720 }, { ...fired().firing, id: 800 }]);
    expect(merged.items.map((f) => f.id)).toEqual([900, 800, 751]);
    expect(merged.nextBeforeId).toBe(750);
    expect(mergeLive({ items: [], nextBeforeId: null }, [{ ...fired().firing, id: 3 }]).items.map((f) => f.id)).toEqual([3]);
  });

  it('remembers live firings per client, once each', () => {
    const client = new QueryClient();
    rememberLiveFiring(client, fired().firing);
    rememberLiveFiring(client, fired().firing);
    expect(liveFiringsFor(client, ID).map((f) => f.id)).toEqual([812]);
    expect(liveFiringsFor(new QueryClient(), ID)).toEqual([]);
  });

  it('takes webhooksAvailable from GET /triggers over anything learned or inferred', () => {
    expect(webhooksAvailability(toTriggerList({ items: [], webhooksAvailable: true }), true)).toBe(true);
    expect(webhooksAvailability(toTriggerList({ items: [], webhooksAvailable: false }), false)).toBe(false);
  });

  it('keeps __proto__ and constructor as plain mapping names through an edit round trip', () => {
    const raw = JSON.parse(
      `{"id":"h","name":"on-push","kind":"WEBHOOK","workflow":{"name":"build"},"webhook":{"path":"/hooks/h","mappings":{"__proto__":"/a","constructor":"/b","ref":"/ref"}}}`,
    ) as unknown;
    const t = toTrigger(raw);
    expect(Object.keys(t.webhook?.mappings ?? {}).sort()).toEqual(['__proto__', 'constructor', 'ref']);
    const form = { ...formFromTrigger(t, 'UTC'), description: 'renamed' };
    const { errors, input } = checkForm(form);
    expect(errors).toEqual({});
    const sent = JSON.parse(JSON.stringify(input)) as { webhook: { mappings: Record<string, string> } };
    expect(Object.entries(sent.webhook.mappings).sort()).toEqual([
      ['__proto__', '/a'],
      ['constructor', '/b'],
      ['ref', '/ref'],
    ]);
    expect(checkForm({ ...form, mappings: [{ param: 'constructor', pointer: '/x' }, { param: 'constructor', pointer: '/y' }] }).errors.mappings).toContain('mapped twice');
  });

  it('shows the local date when a slot falls on another day there, and seconds when slots need them', () => {
    const at = '2026-12-09T23:00:00.000Z';
    expect(localNote(at, 'Europe/Istanbul', 'Europe/Berlin')).toBe('00:00 your time');
    expect(localNote(at, 'Europe/Istanbul', 'America/New_York')).toBe('Wed 9 Dec, 18:00 your time');
    expect(localNote(at, 'UTC', 'UTC')).toBe('your zone too');
    expect(needsSeconds(['2026-12-09T23:00:00.000Z'], '0 0 2 * * *')).toBe(false);
    expect(needsSeconds(['2026-12-09T23:00:00.000Z', '2026-12-09T23:00:10.000Z'], '*/10 * * * * *')).toBe(true);
    expect(needsSeconds(['2026-12-09T23:00:30.000Z'])).toBe(true);
    expect(zoneTime('2026-12-09T23:00:10.000Z', 'UTC', true)).toBe('23:00:10');
  });
});
