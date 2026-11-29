# Deckline Relay protocol 1

This protocol carries opaque streams. It does not replace Deckline application API v1.
Both participants initiate outbound WSS connections. HTTPS/WSS to the relay uses normal
CA and hostname validation. Android then runs the original pinned agent TLS handshake
inside the stream, using the certificate's logical SAN identity. The relay does not
terminate that inner connection. Agent API authentication and QR enrollment stay inside it.

## Provisioning and routes

Only the operator's local CLI creates registrations. A version-1 private bundle contains
`version`, `url` (HTTPS origin), `route` (16 random bytes, base64url), `agentToken`
(32 random bytes), and a distinct `admission` capability (32 random bytes). The registry
stores SHA-256 hashes of both credentials. The agent retains its private bundle to originate
connections. Android receives only admission, never agentToken, in an explicitly initiated QR.
Admission permits attempting tunnels; it cannot authenticate to the inner agent API.
Sharing an agent's admission capability among its enrolled phones does not weaken independent
application-client revocation, but revoking admission requires operator reprovisioning and
new QR verification for those phones. There is no public administration endpoint.

All requests use `Authorization: Bearer …`, never query credentials. Queries are rejected.
Routes, session IDs and credentials must have exact base64url lengths. Unknown paths/roles
are rejected. No request can choose an IP, port, URL or local service to forward to.

1. Agent connects `GET /relay/v1/routes/{route}/agent` with agentToken. Duplicate active
   controls are rejected (409). A single control is allowed per registered route.
2. Android connects `GET /relay/v1/routes/{route}/client` with admission. This connection
   itself owns the client side; there is no second client-attachment endpoint to hijack.
3. The broker creates a random 16-byte session ID and 32-byte role-bound attachment secret.
   It sends exactly this text JSON to the agent control:
   `{"version":1,"type":"open","session":"…","token":"…","expiresAt":1234567890000}`.
   Unknown/duplicate fields, nesting deeper than eight levels, wrong types, unsupported versions and expired control messages
   terminate the connector. Expiry is at most 15 seconds; default pending lifetime is 8 seconds.
4. Agent initiates `GET /relay/v1/routes/{route}/sessions/{session}/agent`, authenticated with
   that single-use attachment secret. Claim happens atomically before upgrade. Wrong route,
   wrong role, duplicate, replayed or expired attachments receive 403. Failed claims do not
   consume the legitimate secret. Once attached, the client is upgraded and matched.
5. Each side sends only nonempty binary messages, at most 16 KiB including fragmented-message
   aggregation. Compression is disabled. The broker forwards bytes unchanged. Android feeds
   this stream to standard JSSE/Conscrypt TLS beneath OkHttp/Retrofit. Inner DNS is synthetic
   and cannot dial or resolve the agent logical name directly; outer relay DNS is normal.
6. Disconnect, cancellation, agent control loss or registration revocation closes both ends.
   Revocation is rechecked every second. No sessions survive a broker restart.

## Bounds and lifecycle

Defaults: 64 registrations, 32 active agents, 64 pending + active sessions total, 8 sessions
per route, 30 requests/minute per observed source and per route, 8-second pending timeout,
60-second application idle timeout, 5-second writes, 15-second heartbeats with 5-second ping
budget, 256 KiB/s per session **per direction**. Bandwidth allows one 16-KiB initial burst.
Maximum aggregate tunnel rate is therefore bounded by session count times the configured
per-direction rate; this is not a single shared global bandwidth bucket.

The CLI caps accepted HTTP connections at `maxAgents + 2*maxSessions + 16`, including
unauthenticated requests and upgraded sockets. Excess connections close before spawning
HTTP goroutines. HTTP header parsing is bounded (8 KiB; Go adds its documented parser
allowance), with header/read/write deadlines. Source-rate entries are capped at 2048 and
expire after a minute; a full map fails closed for new sources. Agent open queues are bounded
by perRoute. Each forwarding direction holds one 16-KiB message buffer plus library framing
state, with backpressure and a write deadline. An Android tunnel holds at most four queued
16-KiB messages plus its current message; overload closes that tunnel. No app-wide Android
listener or proxy exists. At most eight agent tunnel workers run per control connection.

The Go WebSocket library's `NetConn` disables its message read limit, so the agent explicitly
restores 16 KiB **after** wrapping it. The broker uses bounded streaming readers. Netty on
Android bounds HTTP headers, frame payloads and aggregated messages before full allocation.
Inner application response limits remain separate (64 KiB).

## Failure responses and visibility

403: unknown/revoked registration or admission/attachment rejection (deliberately ambiguous).
409: duplicate agent/capacity; 429: rate/session capacity; 503: unavailable agent or registry;
504: attachment deadline. Errors contain no credentials or arbitrary upstream diagnostics.
Minimal `/healthz` and `/readyz` reveal no routes, names, clients or application data.
No tunnel bytes or telemetry are persisted. The relay can observe IPs, routing identifiers,
timing, sizes and volume, deny service, delay packets or substitute another byte stream.
Certificate/SAN pinning and authenticated agent ID checks reject substitution. This is not
an anonymity service. A stolen QR during its 120-second window can enroll; protect terminals.
Compromised endpoints, an operator leaking registration bundles, and traffic analysis remain
outside end-to-end TLS's protections. No relay trust-all or hostname-verification bypass exists.

References: [coder WebSocket](https://github.com/coder/websocket),
[Netty frame bounds](https://netty.io/4.1/api/io/netty/handler/codec/http/websocketx/WebSocketClientProtocolConfig.Builder.html).
