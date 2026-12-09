# Triggers

A trigger starts a workflow run without an operator calling the run endpoint. Flowyard supports cron schedules and signed webhooks. Triggers point to a workflow and can pin a workflow version; otherwise they use the latest version when they fire. Static trigger `params` are passed to the run. Use the operator token for all `/triggers` management routes. The webhook endpoint uses its own per-trigger secret.

See [api.md](api.md#triggers) for the complete request and response shapes.

## Create a cron trigger

Create a trigger with `POST /triggers` and the operator token. Cron expressions accept five fields (seconds are set to zero), six fields including seconds, or the macros `@yearly`, `@annually`, `@monthly`, `@weekly`, `@daily`, `@midnight` and `@hourly`. A schedule must fire at least once and have an interval of at least 10 seconds. Time zones must be region-based IANA names; `UTC` is the only fixed-offset zone.

```json
{
  "name": "nightly-etl",
  "kind": "CRON",
  "workflow": {"name": "etl"},
  "params": {"region": "eu"},
  "cron": {
    "expression": "0 2 * * *",
    "timezone": "Europe/Istanbul",
    "missedRunPolicy": "RUN_ONCE",
    "catchUpLimit": 10
  }
}
```

The five-field expression above runs daily at 02:00 in Istanbul. `POST /triggers/preview` checks an expression and returns its normalized form and upcoming times before saving it. A trigger can be paused and resumed; time spent paused is not caught up. `GET /triggers/{id}` shows the next five schedule slots.

## Missed runs

A scheduled slot is missed when it is more than 60 seconds old when the scheduler handles it. A younger overdue slot fires normally. Choose one policy:

| Policy | What happens to missed slots |
|---|---|
| `SKIP` | Record one skipped firing for the missed slots. |
| `RUN_ONCE` | Run once for the latest missed slot. This is the default. |
| `RUN_ALL` | Run each missed slot, up to `catchUpLimit` (1–100, default 10); record any older excess slots as skipped. |

For example, suppose an hourly trigger is enabled, the service is down for three hours, and it returns at 12:10. The 09:00, 10:00 and 11:00 slots are missed. `SKIP` records a skipped firing; `RUN_ONCE` starts one run for 11:00; `RUN_ALL` starts three runs if its catch-up limit is at least three. Slots while the trigger was paused are not included. The history records skipped and started firings, including the number of slots represented by a catch-up record.

## Time zones and daylight saving time

Cron is evaluated against wall-clock times in the configured zone. If a matching wall time occurs twice when clocks move back, Flowyard fires it once, at the first occurrence. If a matching wall time does not exist when clocks move forward, Flowyard shifts it forward by the size of the daylight-saving gap. For example, a scheduled 02:30 in a one-hour spring gap is treated as 03:30. Use `UTC` when you need fixed spacing without daylight-saving changes.

## Create a webhook

Webhook triggers are available only when the API enforces operator authentication and `FLOWYARD_TRIGGERS_SECRET_KEY` is configured. Create one with `POST /triggers`; the server returns its generated secret once in the creation response. Store it in the sending system's secret store. It cannot be retrieved later.

```json
{
  "name": "on-push",
  "kind": "WEBHOOK",
  "workflow": {"name": "build"},
  "params": {"environment": "ci"},
  "webhook": {
    "bodyParam": "payload",
    "mappings": {"ref": "/ref"},
    "rateLimitPerMinute": 60
  }
}
```

The default `bodyParam` places the complete JSON body in the `payload` run parameter; set it to `null` to omit the whole body. `mappings` copies values selected by RFC 6901 JSON Pointers into top-level run parameters. Mapping values override `bodyParam`, which overrides the trigger's static parameters. A pointer that does not resolve maps to `null`. The rate limit is 1–600 requests per minute (default 60).

## Sign a webhook request

Send `POST /hooks/{triggerId}` (through the dashboard proxy, `/api/hooks/{triggerId}`) with a JSON content type and these headers:

- `X-Flowyard-Timestamp`: Unix time in seconds, decimal, at most 12 digits.
- `X-Flowyard-Signature`: `v1=` followed by the lowercase hexadecimal HMAC-SHA256 of the UTF-8 bytes of `timestamp + "." + raw request body`, using the webhook secret as the UTF-8 key.

The timestamp must be within five minutes of the database clock. Sign the exact bytes sent as the body; changing whitespace after signing changes the signature. This shell example requires `openssl` and `sed`:

```sh
ts=$(date +%s)
body='{"ref":"refs/heads/main"}'
sig=$(printf '%s.%s' "$ts" "$body" | openssl dgst -sha256 -hmac "$FLOWYARD_WEBHOOK_SECRET" -hex | sed 's/^.* //')
curl -X POST "http://127.0.0.1:3000/api/hooks/$TRIGGER_ID" \
  -H 'Content-Type: application/json' \
  -H "X-Flowyard-Timestamp: $ts" \
  -H "X-Flowyard-Signature: v1=$sig" \
  -d "$body"
```

Node.js example using the built-in `crypto` module:

```js
import { createHmac } from 'node:crypto';

const timestamp = Math.floor(Date.now() / 1000).toString();
const body = Buffer.from('{"ref":"refs/heads/main"}', 'utf8');
const signed = Buffer.concat([Buffer.from(`${timestamp}.`, 'utf8'), body]);
const signature = createHmac('sha256', process.env.FLOWYARD_WEBHOOK_SECRET)
  .update(signed)
  .digest('hex');

const response = await fetch(`${process.env.FLOWYARD_URL}/api/hooks/${process.env.TRIGGER_ID}`, {
  method: 'POST',
  headers: {
    'Content-Type': 'application/json',
    'X-Flowyard-Timestamp': timestamp,
    'X-Flowyard-Signature': `v1=${signature}`,
  },
  body,
});
console.log(response.status, await response.text());
```

Up to four comma-separated `v1=` signatures are accepted. A delivery is identified by the hash of its timestamp and raw body, so retrying the same timestamp and body returns the original result as a duplicate, as long as the retry is signed with a currently valid secret (a secret past its rotation grace gets `401`, not the stored result). To intentionally start another run for identical content, use a fresh timestamp. An empty body is JSON `null`; a body of only whitespace is `400`.

## Secret and wrapping-key rotation

Rotate a webhook secret with `POST /triggers/{id}/secret`. The response contains the new secret once. The old secret remains valid for 24 hours, and callers may send signatures made with both old and new secrets during that grace period. A second rotation during the grace period drops the older secret. If the stored secret cannot be decrypted, rotation is a recovery rotation and gives no grace period; update the sender promptly.

The API encrypts webhook secrets at rest. Set `FLOWYARD_TRIGGERS_SECRET_KEY` to base64 encoding of exactly 32 random bytes. Generate one with:

```sh
openssl rand -base64 32
```

Set the same key on every API replica. For wrapping-key rotation, deploy the new key as `FLOWYARD_TRIGGERS_SECRET_KEY` and the old key as `FLOWYARD_TRIGGERS_SECRET_KEY_PREVIOUS` on every replica. The leader re-wraps stored secrets under the new key. Wait for the `flowyard_trigger_secrets_stale` gauge to reach zero, then remove `FLOWYARD_TRIGGERS_SECRET_KEY_PREVIOUS`. Keep a secure backup of the old key until re-wrapping is complete. If a required key is lost, affected webhook secrets cannot be read; rotate those webhook secrets to recover.

## Limits

- At most 1,000 triggers.
- Cron interval is at least 10 seconds; each expression is checked exactly, not sampled, in elapsed time: across a spring-forward gap, `01:59:55` and `03:00:00` are 5 seconds apart and refused.
- Catch-up limit is 1–100, default 10. A large missed backlog is bounded; history reports when the missed count was capped.
- Webhook body is at most 64 KiB and must be JSON with content type `application/json` or `*/*+json`.
- A webhook timestamp is valid for five minutes; identical signed bytes are deduplicated.
- Webhook rate limit is 1–600 per minute per trigger, cluster-wide (default 60). An additional per-replica ingress throttle can also return `429`.
- Firing history is retained for 30 days, with at most 1,000 rows per trigger.

## Troubleshooting by status code

For webhook errors, the response is problem+json and rejected requests are not recorded.

| Status | Meaning and next step |
|---|---|
| `400` | Malformed JSON or a body containing U+0000 on a hook; on management routes, a trigger input or expression validation error. Check the response detail and request fields. |
| `401` | Signature, timestamp, trigger id, trigger kind, or secret could not be authenticated. Check the exact body bytes, timestamp, secret and signature format. |
| `404` | Webhook routes are unavailable, or the path does not exactly match `/hooks/{lowercase-uuid}` (through the proxy `/api/hooks/{id}`, no query string). Check `FLOWYARD_TRIGGERS_SECRET_KEY`, enforced authentication and the path. An unknown trigger id answers `401`, not `404`. |
| `405` | The hook path was called with a method other than `POST` (`Allow: POST`). |
| `409` | The webhook trigger is paused. (Management routes also use `409` for a taken name, the trigger limit, or an action that does not apply to the trigger kind or to an unavailable webhook.) |
| `413` | Request body exceeds 64 KiB. |
| `415` | Content type is not JSON. Use `application/json` or a `+json` type. |
| `429` | Configured webhook rate limit or ingress throttle was reached. Honor `Retry-After` and retry later. |
| `503` | Trigger row is busy or the service is temporarily unavailable. Honor `Retry-After: 1` and retry with the same timestamp and body. |

An accepted request returns `202`. An identical retry returns `200` with `duplicate: true`. Run creation can fail after a request is accepted; inspect the firing history for its outcome and reason. Cron firings and webhook deliveries are protected by a database lock and unique key, so retries and leader changes do not start a second run for the same slot or delivery.
