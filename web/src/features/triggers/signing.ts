/** Signing examples shown on a webhook trigger: HMAC-SHA256 over timestamp + "." + body. */

export function shellExample(url: string): string {
  return [
    '# the secret shown once, when it was created or rotated',
    "SECRET='fys_...'",
    `URL='${url}'`,
    `BODY='{"ref":"refs/heads/main"}'`,
    'TS=$(date +%s)',
    `SIG=$(printf '%s.%s' "$TS" "$BODY" \\`,
    `  | openssl dgst -sha256 -hmac "$SECRET" -hex | sed 's/^.* //')`,
    'curl -sS -X POST "$URL" \\',
    "  -H 'Content-Type: application/json' \\",
    '  -H "X-Flowyard-Timestamp: $TS" \\',
    '  -H "X-Flowyard-Signature: v1=$SIG" \\',
    '  --data-binary "$BODY"',
  ].join('\n');
}

export function nodeExample(url: string): string {
  return [
    "import { createHmac } from 'node:crypto';",
    '',
    `const url = '${url}';`,
    'const secret = process.env.FLOWYARD_WEBHOOK_SECRET; // the secret shown once',
    "const body = JSON.stringify({ ref: 'refs/heads/main' });",
    'const timestamp = Math.floor(Date.now() / 1000).toString();',
    "const signature = createHmac('sha256', secret).update(`${timestamp}.${body}`).digest('hex');",
    '',
    'const response = await fetch(url, {',
    "  method: 'POST',",
    '  headers: {',
    "    'Content-Type': 'application/json',",
    "    'X-Flowyard-Timestamp': timestamp,",
    "    'X-Flowyard-Signature': `v1=${signature}`,",
    '  },',
    '  body,',
    '});',
    'console.log(response.status, await response.json());',
  ].join('\n');
}
