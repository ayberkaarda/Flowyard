/**
 * A cron expression in plain words, for the common shapes. Anything unusual returns null and the
 * screen shows the expression alone: a wrong sentence is worse than none.
 */

const DAYS = ['Sunday', 'Monday', 'Tuesday', 'Wednesday', 'Thursday', 'Friday', 'Saturday'];
const DAY_NAMES: Record<string, number> = { SUN: 0, MON: 1, TUE: 2, WED: 3, THU: 4, FRI: 5, SAT: 6 };
const MONTHS = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];
const MONTH_NAMES: Record<string, number> = Object.fromEntries(MONTHS.map((m, i) => [m.toUpperCase(), i + 1]));

const MACROS: Record<string, string> = {
  '@yearly': '0 0 0 1 1 *',
  '@annually': '0 0 0 1 1 *',
  '@monthly': '0 0 0 1 * *',
  '@weekly': '0 0 0 * * 0',
  '@daily': '0 0 0 * * *',
  '@midnight': '0 0 0 * * *',
  '@hourly': '0 0 * * * *',
};

const pad = (n: number) => String(n).padStart(2, '0');
const isNum = (f: string) => /^\d+$/.test(f);
const step = (f: string): number | null => {
  const m = /^(?:\*|0)\/(\d+)$/.exec(f);
  return m ? Number(m[1]) : null;
};

function ordinal(n: number): string {
  const rem100 = n % 100;
  if (rem100 >= 11 && rem100 <= 13) return `${n}th`;
  const rem = n % 10;
  return `${n}${rem === 1 ? 'st' : rem === 2 ? 'nd' : rem === 3 ? 'rd' : 'th'}`;
}

function dayIndex(token: string): number | null {
  const up = token.toUpperCase();
  if (up in DAY_NAMES) return DAY_NAMES[up] ?? null;
  if (!isNum(up)) return null;
  const n = Number(up);
  return n >= 0 && n <= 7 ? n % 7 : null;
}

/** Weekday field to words: "Mondays", "weekdays", "Mon, Wed and Fri"; null when it cannot be said simply. */
function weekdays(field: string): string | null {
  const up = field.toUpperCase();
  if (up === 'MON-FRI' || up === '1-5') return 'weekdays';
  if (up === 'SAT,SUN' || up === 'SUN,SAT' || up === '6,0' || up === '0,6' || up === '6,7' || up === '6-7') return 'weekends';
  const parts = up.split(',');
  const idx = parts.map(dayIndex);
  if (idx.some((i) => i === null)) return null;
  const names = (idx as number[]).map((i) => DAYS[i] ?? '');
  if (names.length === 1) return `${names[0]}s`;
  const short = names.map((n) => n.slice(0, 3));
  return `${short.slice(0, -1).join(', ')} and ${short[short.length - 1]}`;
}

function monthIndex(token: string): number | null {
  const up = token.toUpperCase();
  if (up in MONTH_NAMES) return MONTH_NAMES[up] ?? null;
  return isNum(up) && Number(up) >= 1 && Number(up) <= 12 ? Number(up) : null;
}

/** Splits into the 6-field form (seconds first); macros and 5-field expressions are widened. */
export function cronFields(expression: string): string[] | null {
  const trimmed = expression.trim();
  const macro = MACROS[trimmed.toLowerCase()];
  const fields = (macro ?? trimmed).split(/\s+/).filter(Boolean);
  if (fields.length === 5) return ['0', ...fields];
  return fields.length === 6 ? fields : null;
}

export function cronInWords(expression: string): string | null {
  const f = cronFields(expression);
  if (!f) return null;
  const [sec = '', min = '', hour = '', dom = '', mon = '', dow = ''] = f;
  const anyDay = (dom === '*' || dom === '?') && (dow === '*' || dow === '?');

  // Sub-hour repetition.
  const secStep = step(sec);
  if (secStep !== null && min === '*' && hour === '*' && anyDay && mon === '*') return secStep === 1 ? 'Every second' : `Every ${secStep} seconds`;
  if (sec === '*' && min === '*' && hour === '*' && anyDay && mon === '*') return 'Every second';
  if (!isNum(sec)) return null;
  const minStep = step(min);
  if (minStep !== null && hour === '*' && anyDay && mon === '*' && Number(sec) === 0) return minStep === 1 ? 'Every minute' : `Every ${minStep} minutes`;
  if (min === '*' && hour === '*' && anyDay && mon === '*' && Number(sec) === 0) return 'Every minute';
  if (!isNum(min)) return null;
  const secSuffix = Number(sec) === 0 ? '' : `:${pad(Number(sec))}`;
  if (hour === '*' && anyDay && mon === '*') return `Every hour at :${pad(Number(min))}${secSuffix}`;
  const hourStep = step(hour);
  if (hourStep !== null && anyDay && mon === '*') return `Every ${hourStep} hours at :${pad(Number(min))}${secSuffix}`;

  // A fixed time of day, or a few.
  const hours = hour.split(',');
  if (!hours.every(isNum)) return null;
  const times = hours.map((h) => `${pad(Number(h))}:${pad(Number(min))}${secSuffix}`);
  const at = times.length === 1 ? times[0] : `${times.slice(0, -1).join(', ')} and ${times[times.length - 1]}`;

  if (anyDay && mon === '*') return `Every day at ${at}`;
  if ((dom === '*' || dom === '?') && mon === '*') {
    const days = weekdays(dow);
    if (!days) return null;
    return `${days.charAt(0).toUpperCase()}${days.slice(1)} at ${at}`;
  }
  if (isNum(dom) && (dow === '*' || dow === '?')) {
    const day = Number(dom);
    if (mon === '*') return `Monthly on the ${ordinal(day)} at ${at}`;
    const month = monthIndex(mon);
    if (month !== null) return `Every year on ${day} ${MONTHS[month - 1] ?? ''} at ${at}`;
  }
  if (dom === 'L' && (dow === '*' || dow === '?') && mon === '*') return `Monthly on the last day at ${at}`;
  return null;
}
