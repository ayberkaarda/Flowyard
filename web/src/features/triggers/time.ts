/** Times of a trigger, read in the trigger's own zone and in the browser's. */

const formatters = new Map<string, Intl.DateTimeFormat>();

function fmt(zone: string, options: Intl.DateTimeFormatOptions): Intl.DateTimeFormat {
  const key = `${zone}|${JSON.stringify(options)}`;
  let f = formatters.get(key);
  if (!f) {
    try {
      f = new Intl.DateTimeFormat('en-GB', { ...options, timeZone: zone });
    } catch {
      f = new Intl.DateTimeFormat('en-GB', { ...options, timeZone: 'UTC' });
    }
    formatters.set(key, f);
  }
  return f;
}

const parse = (iso: string | null | undefined): Date | null => {
  if (!iso) return null;
  const d = new Date(iso);
  return Number.isNaN(d.getTime()) ? null : d;
};

export function browserZone(): string {
  try {
    return Intl.DateTimeFormat().resolvedOptions().timeZone || 'UTC';
  } catch {
    return 'UTC';
  }
}

/** 02:00 in `zone`. */
export function zoneTime(iso: string | null | undefined, zone: string, seconds = false): string {
  const d = parse(iso);
  if (!d) return '—';
  return fmt(zone, { hour: '2-digit', minute: '2-digit', ...(seconds ? { second: '2-digit' } : {}), hourCycle: 'h23' }).format(d);
}

/** Thu 10 Dec in `zone`. */
export function zoneDay(iso: string | null | undefined, zone: string): string {
  const d = parse(iso);
  if (!d) return '—';
  const parts = fmt(zone, { weekday: 'short', day: 'numeric', month: 'short' }).formatToParts(d);
  const get = (type: string) => parts.find((p) => p.type === type)?.value ?? '';
  return `${get('weekday')} ${get('day')} ${get('month')}`;
}

/** 10 Dec, 02:00 in `zone`. */
export function zoneDayTime(iso: string | null | undefined, zone: string, seconds = false): string {
  const d = parse(iso);
  if (!d) return '—';
  const parts = fmt(zone, { day: 'numeric', month: 'short' }).formatToParts(d);
  const get = (type: string) => parts.find((p) => p.type === type)?.value ?? '';
  return `${get('day')} ${get('month')}, ${zoneTime(iso, zone, seconds)}`;
}

/** The last segment of an IANA id, readable: Europe/Istanbul -> Istanbul, America/New_York -> New York. */
export function zoneCity(zone: string): string {
  if (zone === 'UTC' || zone === 'Etc/UTC') return 'UTC';
  return (zone.split('/').pop() ?? zone).replace(/_/g, ' ');
}

/** Whether two zones show the same wall time at this instant (then a time is shown once). */
export function sameWallTime(iso: string, a: string, b: string): boolean {
  return a === b || zoneDayTime(iso, a) === zoneDayTime(iso, b);
}

/** "in 12 h 45 min", "in 3 days", "in 40 s", "now", "5 min ago". */
export function relative(iso: string | null | undefined, now: number): string {
  const d = parse(iso);
  if (!d) return '—';
  const diff = d.getTime() - now;
  const past = diff < 0;
  const s = Math.round(Math.abs(diff) / 1000);
  let text: string;
  if (s < 1) return 'now';
  if (s < 60) text = `${s} s`;
  else if (s < 3600) text = `${Math.floor(s / 60)} min`;
  else if (s < 86_400) {
    const h = Math.floor(s / 3600);
    const m = Math.floor((s % 3600) / 60);
    text = m > 0 ? `${h} h ${m} min` : `${h} h`;
  } else {
    const days = Math.floor(s / 86_400);
    text = days === 1 ? '1 day' : `${days} days`;
  }
  return past ? `${text} ago` : `in ${text}`;
}

/** Seconds as the largest whole unit that reads well: 10 s, 15 min, 1 h 30 min, 24 h, 7 days. */
export function intervalWords(seconds: number | null): string {
  if (seconds === null || !Number.isFinite(seconds) || seconds < 0) return '—';
  if (seconds < 60) return `${seconds} s`;
  if (seconds < 3600) return seconds % 60 === 0 ? `${seconds / 60} min` : `${Math.floor(seconds / 60)} min ${seconds % 60} s`;
  if (seconds <= 86_400) {
    const h = Math.floor(seconds / 3600);
    const m = Math.round((seconds % 3600) / 60);
    return m > 0 ? `${h} h ${m} min` : `${h} h`;
  }
  const days = seconds / 86_400;
  return Number.isInteger(days) ? `${days} days` : `${Math.round(days * 10) / 10} days`;
}

/** UTC offset in minutes of `zone` at `date`. */
function offsetMinutes(zone: string, date: Date): number {
  const parts = fmt(zone, { year: 'numeric', month: 'numeric', day: 'numeric', hour: 'numeric', minute: 'numeric', hourCycle: 'h23' }).formatToParts(date);
  const get = (type: string) => Number(parts.find((p) => p.type === type)?.value ?? 0);
  const asUtc = Date.UTC(get('year'), get('month') - 1, get('day'), get('hour') % 24, get('minute'));
  return Math.round((asUtc - date.getTime()) / 60_000);
}

/** Whether the zone moves its clocks this year (then the form explains the DST rules). */
export function zoneHasClockChanges(zone: string, year = new Date().getFullYear()): boolean {
  try {
    const offsets = new Set([0, 3, 6, 9].map((month) => offsetMinutes(zone, new Date(Date.UTC(year, month, 1, 12)))));
    return offsets.size > 1;
  } catch {
    return false;
  }
}

/** Zones for the picker: UTC first, then the browser's, then every other one the browser knows. */
export function timeZoneOptions(current?: string): string[] {
  let all: string[];
  try {
    const supported = (Intl as unknown as { supportedValuesOf?: (key: string) => string[] }).supportedValuesOf;
    all = supported ? supported('timeZone') : [];
  } catch {
    all = [];
  }
  const own = browserZone();
  const ordered = ['UTC', own, ...(current ? [current] : []), ...all];
  return [...new Set(ordered.filter((z) => z && z !== 'Etc/UTC'))];
}

/** Hours and minutes left, h:mm (12:45), or whole days past one day (3 d). */
export function untilClock(ms: number): string {
  const minutes = Math.max(0, Math.ceil(ms / 60_000));
  if (minutes >= 1440) return `${Math.floor(minutes / 1440)} d`;
  return `${Math.floor(minutes / 60)}:${String(minutes % 60).padStart(2, '0')}`;
}

/** Whether a schedule has slots within a minute of each other's wall time, so seconds must show. */
export function needsSeconds(times: readonly string[], normalized?: string | null): boolean {
  const secondsField = normalized?.trim().split(/\s+/)[0];
  if (secondsField !== undefined && secondsField !== '' && secondsField !== '0' && normalized?.trim().split(/\s+/).length === 6) return true;
  return times.some((t) => {
    const d = new Date(t);
    return !Number.isNaN(d.getTime()) && d.getUTCSeconds() !== 0;
  });
}

/**
 * A slot as the browser's clock reads it, beside the trigger's own: "your zone too", "00:00 your
 * time", or with the local date when it falls on another day there ("Wed 9 Dec, 23:00 your time").
 */
export function localNote(iso: string, triggerZone: string, zone: string, seconds = false): string {
  if (sameWallTime(iso, triggerZone, zone)) return 'your zone too';
  const time = zoneTime(iso, zone, seconds);
  return zoneDay(iso, zone) === zoneDay(iso, triggerZone) ? `${time} your time` : `${zoneDay(iso, zone)}, ${time} your time`;
}
