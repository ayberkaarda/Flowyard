import type { InfiniteData } from '@tanstack/react-query';
import type { Firing, FiringPage, Trigger, TriggerList } from '../../api/triggers';
import type { TriggerFired } from '../../events/eventTypes';

/**
 * Pure folds of live trigger events into cached reads. A trigger.fired carries the whole firing
 * row and the trigger's next slot, so neither the list row nor the history needs a refetch.
 */

const time = (iso: string | null | undefined): number => {
  const t = iso ? Date.parse(iso) : NaN;
  return Number.isNaN(t) ? -Infinity : t;
};

/**
 * The trigger after one of its firings: newest last firing, the cursor the event reports, past
 * slots dropped. A firing already known (equal id) changes nothing, and a cursor older than the
 * cached schedule change (an edit or resume committed after the firing) is not applied.
 */
export function applyFired(trigger: Trigger, event: TriggerFired): Trigger {
  if (trigger.id !== event.triggerId) return trigger;
  if (trigger.lastFiring && event.firing.id <= trigger.lastFiring.id) return trigger;
  const lastFiring = event.firing;
  if (!trigger.cron) return { ...trigger, lastFiring };
  const changedAfter = time(trigger.updatedAt) > time(event.firing.firedAt);
  if (changedAfter) return { ...trigger, lastFiring };
  const nextFireAt = event.nextFireAt;
  const cutoff = time(nextFireAt);
  const upcoming = nextFireAt === null ? [] : trigger.upcoming.filter((t) => time(t) >= cutoff);
  return { ...trigger, lastFiring, cron: { ...trigger.cron, nextFireAt }, upcoming };
}

/** Folds a firing into the list. `known` is false when the list does not hold that trigger. */
export function applyFiredToList(list: TriggerList, event: TriggerFired): { list: TriggerList; known: boolean } {
  const index = list.items.findIndex((t) => t.id === event.triggerId);
  const hit = list.items[index];
  if (!hit) return { list, known: false };
  const items = [...list.items];
  items[index] = applyFired(hit, event);
  return { list: { ...list, items }, known: true };
}

/** Puts a trigger the API just answered with into the list in place of its old copy. */
export function replaceInList(list: TriggerList, trigger: Trigger): TriggerList {
  if (!list.items.some((t) => t.id === trigger.id)) return list;
  // GET /triggers carries no `upcoming`; keep the list's shape.
  return { ...list, items: list.items.map((t) => (t.id === trigger.id ? { ...trigger, upcoming: [] } : t)) };
}

export function removeFromList(list: TriggerList, id: string): TriggerList {
  return list.items.some((t) => t.id === id) ? { ...list, items: list.items.filter((t) => t.id !== id) } : list;
}

export type FiringPages = InfiniteData<FiringPage>;

/** Adds a firing to the loaded history, newest first, once. */
export function prependFiring(data: FiringPages, firing: Firing): FiringPages {
  if (data.pages.some((p) => p.items.some((f) => f.id === firing.id))) return data;
  const [first, ...rest] = data.pages;
  if (!first) return { ...data, pages: [{ items: [firing], nextBeforeId: null }], pageParams: [null] };
  const items = [...first.items, firing].sort((a, b) => b.id - a.id);
  return { ...data, pages: [{ ...first, items }, ...rest] };
}

/** Every loaded firing, newest first, without the duplicates a page boundary can produce. */
export function flattenFirings(data: FiringPages | undefined): Firing[] {
  if (!data) return [];
  const seen = new Set<number>();
  const out: Firing[] = [];
  for (const page of data.pages) {
    for (const f of page.items) {
      if (seen.has(f.id)) continue;
      seen.add(f.id);
      out.push(f);
    }
  }
  return out.sort((a, b) => b.id - a.id);
}

/**
 * Whether this deployment takes webhooks. GET /triggers says so (`webhooksAvailable`) and is the
 * source of truth; only an API without the field falls back to the listed webhooks and to a
 * refused creation this session. Null: nobody knows yet.
 */
export function webhooksAvailability(list: TriggerList | undefined, learnedOff: boolean): boolean | null {
  if (list && list.webhooksAvailable !== null) return list.webhooksAvailable;
  if (learnedOff) return false;
  if (!list) return null;
  const hooks = list.items.filter((t) => t.webhook);
  if (hooks.length === 0) return null;
  return hooks.every((t) => t.webhook?.available !== false);
}

/** The soonest scheduled slot among enabled cron triggers, as epoch millis. */
export function nextScheduled(list: TriggerList | undefined): number | null {
  let best: number | null = null;
  for (const t of list?.items ?? []) {
    if (!t.enabled || !t.cron?.nextFireAt) continue;
    const at = Date.parse(t.cron.nextFireAt);
    if (!Number.isNaN(at) && (best === null || at < best)) best = at;
  }
  return best;
}
