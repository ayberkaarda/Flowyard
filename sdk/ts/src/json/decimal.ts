import { JsonNumber } from './value.ts';

/** A number literal as sign, significant digits and exponent: `1.50` and `15e-1` give the same triple. */
function normalize(literal: string): { negative: boolean; digits: string; exponent: bigint } {
  const m = /^(-?)(\d+)(?:\.(\d+))?(?:[eE]([-+]?\d+))?$/.exec(literal);
  if (m === null) {
    throw new Error(`not a JSON number: ${literal}`);
  }
  const intPart = m[2] ?? '';
  const fraction = m[3] ?? '';
  let digits = intPart + fraction;
  let exponent = BigInt(m[4] ?? '0') - BigInt(fraction.length);
  const lead = digits.search(/[1-9]/);
  if (lead < 0) {
    return { negative: false, digits: '0', exponent: 0n };
  }
  digits = digits.slice(lead);
  const trail = /0+$/.exec(digits);
  if (trail !== null) {
    exponent += BigInt(trail[0].length);
    digits = digits.slice(0, digits.length - trail[0].length);
  }
  return { negative: m[1] === '-', digits, exponent };
}

/** Whether two number literals denote the same exact decimal value (`1.50` equals `1.5`, `1e2` equals `100`). */
export function sameNumber(a: JsonNumber, b: JsonNumber): boolean {
  const x = normalize(a.literal);
  const y = normalize(b.literal);
  return x.negative === y.negative && x.digits === y.digits && x.exponent === y.exponent;
}

/** Whether a literal with a fraction or exponent is beyond the finite `double` range. */
export function beyondDouble(literal: string): boolean {
  return /[.eE]/.test(literal) && !Number.isFinite(Number(literal));
}
