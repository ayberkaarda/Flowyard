import type { QueryClient } from '@tanstack/react-query';
import type { Firing, FiringPage } from '../../api/triggers';

/**
 * Firings this tab received over the stream, per trigger, kept beside the query cache. A history
 * read that was in flight while they arrived (the first load, a reconnect, a refetch) answers
 * with rows from before them; its first page is merged with these, so a live row is never lost
 * or overwritten by an older answer.
 */
const KEEP = 200;
const registries = new WeakMap<QueryClient, Map<string, Firing[]>>();

function registry(client: QueryClient): Map<string, Firing[]> {
  let map = registries.get(client);
  if (!map) {
    map = new Map();
    registries.set(client, map);
  }
  return map;
}

export function rememberLiveFiring(client: QueryClient, firing: Firing) {
  const map = registry(client);
  const list = map.get(firing.triggerId) ?? [];
  if (list.some((f) => f.id === firing.id)) return;
  map.set(firing.triggerId, [firing, ...list].sort((a, b) => b.id - a.id).slice(0, KEEP));
}

export function liveFiringsFor(client: QueryClient, triggerId: string): Firing[] {
  return registry(client).get(triggerId) ?? [];
}

/** The first history page with the live rows that belong in it; the page's cursor is kept. */
export function mergeLive(page: FiringPage, live: Firing[]): FiringPage {
  if (live.length === 0) return page;
  const ids = new Set(page.items.map((f) => f.id));
  const oldest = page.items.reduce((min, f) => Math.min(min, f.id), Infinity);
  const fits = live.filter((f) => !ids.has(f.id) && (page.nextBeforeId === null || f.id > oldest));
  if (fits.length === 0) return page;
  return { ...page, items: [...page.items, ...fits].sort((a, b) => b.id - a.id) };
}
