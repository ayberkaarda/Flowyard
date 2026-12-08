import { apiPost } from './client';
import { obj } from './normalize';
import type { EventTicket } from './types';

/**
 * EventSource cannot send an Authorization header, so each (re)connect first trades the token
 * for a single-use ticket (valid about 30 s) that goes in the stream URL instead.
 */
export async function fetchEventTicket(): Promise<EventTicket> {
  const o = obj(await apiPost('/events/tickets'));
  if (typeof o.ticket !== 'string' || o.ticket === '') throw new Error('The API returned no event ticket.');
  return { ticket: o.ticket, expiresAt: typeof o.expiresAt === 'string' ? o.expiresAt : null };
}
