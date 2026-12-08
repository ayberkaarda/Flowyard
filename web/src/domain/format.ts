const pad2 = (n: number) => String(n).padStart(2, '0');

function toDate(value: string | number | Date | null | undefined): Date | null {
  if (value === null || value === undefined) return null;
  const date = value instanceof Date ? value : new Date(value);
  return Number.isNaN(date.getTime()) ? null : date;
}

/** Wall-clock time, 24 h: 14:02:41. */
export function clock(value: string | number | Date | null | undefined): string {
  const d = toDate(value);
  return d ? `${pad2(d.getHours())}:${pad2(d.getMinutes())}:${pad2(d.getSeconds())}` : '—';
}

const MONTHS = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];

/** 2 Dec */
export function dayMonth(value: string | null | undefined): string {
  const d = toDate(value);
  return d ? `${d.getDate()} ${MONTHS[d.getMonth()] ?? ''}` : '—';
}

/** 2 Dec, 14:20 */
export function dayMonthTime(value: string | null | undefined): string {
  const d = toDate(value);
  return d ? `${dayMonth(value)}, ${pad2(d.getHours())}:${pad2(d.getMinutes())}` : '—';
}

/** Short, readable run handle derived from the id: "3f2a91". */
export function shortId(id: string): string {
  return id.replace(/-/g, '').slice(0, 6);
}

/** Human duration for tables: 840 ms, 31 s, 1 min 03 s, 2 h 05 min. */
export function duration(ms: number): string {
  if (!Number.isFinite(ms) || ms < 0) return '—';
  if (ms < 1000) return `${Math.round(ms)} ms`;
  const totalSeconds = Math.floor(ms / 1000);
  if (totalSeconds < 60) return `${totalSeconds} s`;
  const minutes = Math.floor(totalSeconds / 60);
  if (minutes < 60) return `${minutes} min ${pad2(totalSeconds % 60)} s`;
  return `${Math.floor(minutes / 60)} h ${pad2(minutes % 60)} min`;
}

/** Compact elapsed numeral: 0:07, 1:03, 1:02:09. */
export function elapsedClock(ms: number): string {
  if (!Number.isFinite(ms) || ms < 0) return '0:00';
  const totalSeconds = Math.floor(ms / 1000);
  const h = Math.floor(totalSeconds / 3600);
  const m = Math.floor((totalSeconds % 3600) / 60);
  const s = totalSeconds % 60;
  return h > 0 ? `${h}:${pad2(m)}:${pad2(s)}` : `${m}:${pad2(s)}`;
}

/** Seconds, rounded up so a countdown never shows 0 while time is left. */
export function secondsLeft(ms: number): number {
  return ms <= 0 ? 0 : Math.ceil(ms / 1000);
}

export function plural(n: number, one: string, many = `${one}s`): string {
  return `${n} ${n === 1 ? one : many}`;
}

/** Two-digit attempt label: 01, 02 … */
export function attemptNo(n: number): string {
  return pad2(n);
}
