/**
 * When each firing reached this tab over the stream, so a row that just arrived can glow for a
 * moment. Rows read from the API never glow; only live ones do.
 */
const arrived = new Map<number, number>();
const KEEP_MS = 10_000;

export function noteArrival(firingId: number, at = Date.now()) {
  arrived.set(firingId, at);
  for (const [id, t] of arrived) if (at - t > KEEP_MS) arrived.delete(id);
}

export function arrivedRecently(firingId: number | null | undefined, now: number, windowMs = 2500): boolean {
  if (firingId === null || firingId === undefined) return false;
  const at = arrived.get(firingId);
  return at !== undefined && now - at <= windowMs;
}
