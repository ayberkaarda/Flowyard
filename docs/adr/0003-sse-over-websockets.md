# ADR 0003: Server-Sent Events for the live dashboard

Status: Accepted

## Context

The dashboard must show task state changes and logs as they happen, without polling. Traffic is almost entirely one-way: the server pushes events and the browser only needs to subscribe to a run. User actions such as cancel or requeue are ordinary REST calls.

## Decision

We stream events to the browser with Server-Sent Events from `GET /events?runId=`, with event types `task.state_changed`, `task.log` and `run.finished`. State changes are published by PostgreSQL `LISTEN/NOTIFY` and fanned out in memory to the connected SSE clients. The browser uses the standard `EventSource` API, which reconnects automatically and can resume using `Last-Event-ID`.

## Consequences

- SSE is plain HTTP, so it works through proxies, load balancers and standard authentication without a protocol upgrade.
- Reconnection and event ids come built in, which keeps the client small.
- The channel is one-way only. Any future need for client-to-server streaming would require a separate mechanism.
- Each client holds an open connection, so we must watch connection limits. Virtual threads help on the server side, and HTTP/2 removes the per-origin limit in browsers.
- `NOTIFY` payloads are small and best effort. Clients that reconnect should refetch the current run state through REST to fill any gap.

## Alternatives considered

- WebSockets: full duplex and widely supported, but we do not need the second direction. They add upgrade handling, custom reconnection and message framing for no gain here.
- Polling over REST: simplest, but it adds latency and load that grow with the number of open dashboards, and it conflicts with our goal of near-immediate updates.
- Long polling: works everywhere, but it is more awkward than SSE for continuous streams such as logs.
