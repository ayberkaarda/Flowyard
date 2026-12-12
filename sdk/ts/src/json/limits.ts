/** Limits of the compiler (ADR 0011): within them its output is exactly the source's value. */
export interface CompileLimits {
  /** Source size in UTF-8 bytes; the API's default `max-body-bytes`. */
  readonly maxBytes: number;
  /** Nesting depth of collections. */
  readonly maxDepth: number;
  /** Characters of one number literal; the longest the API's JSON parser accepts by default. */
  readonly maxNumberLength: number;
}

export const DEFAULT_LIMITS: CompileLimits = { maxBytes: 1024 * 1024, maxDepth: 64, maxNumberLength: 1000 };

/** UTF-8 size of a string. */
export function utf8Length(text: string): number {
  return new TextEncoder().encode(text).length;
}

/**
 * Decodes source bytes: UTF-8 only, an optional leading UTF-8 byte order mark dropped. Returns null for anything
 * else (UTF-16 or UTF-32, recognised by a byte order mark or by NUL bytes, and invalid sequences).
 */
export function decodeUtf8(bytes: Uint8Array): string | null {
  if (bytes.length >= 2 && ((bytes[0] === 0xff && bytes[1] === 0xfe) || (bytes[0] === 0xfe && bytes[1] === 0xff))) {
    return null;
  }
  if (bytes.length >= 4 && bytes[0] === 0 && bytes[1] === 0 && bytes[2] === 0xfe && bytes[3] === 0xff) {
    return null;
  }
  if (bytes.includes(0)) {
    return null;
  }
  try {
    const text = new TextDecoder('utf-8', { fatal: true, ignoreBOM: false }).decode(bytes);
    return text;
  } catch {
    return null;
  }
}
