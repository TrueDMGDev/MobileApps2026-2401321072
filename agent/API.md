# Deckline API v1 (M3.1)

Read-only telemetry and locally authorized short-lived enrollment are implemented.
There is no action, media, shell, discovery or configuration-write endpoint. API version is the integer `1`;
clients reject other versions and ignore additive unknown fields.

Telemetry requests require HTTPS and `Authorization: Bearer <token>`. WSS sends the
same header in its handshake. Tokens in query strings are rejected, as are browser
Origin headers, nonempty GET bodies, and methods other than GET on telemetry routes. There are no
redirects. Invalid authentication returns 401 before route lookup or WS upgrade.
JSON errors have `error.code` and a sanitized `error.message`; responses are no-store.
Authentication attempts are limited per actual remote IP (five failures / 30 seconds,
128 tracked IPs), without trusting forwarded headers. Excess load returns 429.

## Endpoints

- `GET /api/v1/info`: `id` (stable random agent ID), `name`, `version`, `apiVersion`,
  `os`, `cpuModel`, `capabilities` (currently `telemetry`, `telemetry.stream`), `gpus`,
  and optional `networkInterface`. GPU inventory represents startup discovery;
  current availability is authoritative in each telemetry snapshot.
- `GET /api/v1/telemetry`: latest shared snapshot.
- `GET /api/v1/telemetry/stream`: authenticated WSS, approximately one snapshot per
  second, identical schema to REST. Server-to-client text messages only. Application
  input is rejected; read limit 1024 bytes, snapshots at most 65536 bytes. Ping/pong
  interval 15 seconds. Credential rotation/revocation closes existing streams with
  code 1008 within approximately one second.

Snapshot fields:

| Field | Meaning |
|---|---|
| `type`, `apiVersion`, `timestamp` | `telemetry`, integer 1, UTC RFC3339Nano observation time |
| `cpuUsagePercent` | Aggregate CPU utilization over counter deltas, 0–100 |
| `cpuTemperatureC`, `cpuTemperatureSensor` | Celsius and optional explicit hwmon source label |
| `memoryUsedBytes`, `memoryAvailableBytes`, `memoryTotalBytes`, `memoryUsagePercent` | Used = total − MemAvailable, bytes and 0–100 percent |
| `networkInterface` | Optional selected single interface name |
| `networkDownloadBytesPerSecond`, `networkUploadBytesPerSecond` | RX/TX deltas divided by actual elapsed monotonic time |
| `gpus` | Array (possibly empty), stable PCI IDs, never card enumeration indices |

Each GPU has `id`, `name`, nullable `usagePercent`, `temperatureC` (edge),
`hotspotTemperatureC` (junction), `vramUsedBytes`, `vramTotalBytes`, and
`vramUsagePercent`. Names fall back to vendor/device PCI identifiers when sysfs
has no product name. A missing metric is JSON null; zero is a real observation.
CPU/network need two observations. Counter reset, source loss, nonpositive elapsed
time, or gaps above 10 seconds yield unavailable rates instead of spikes/zeros.

## Resource/lifecycle limits

One shared 1 Hz sampler; no per-client hardware collectors. Every subscriber has
one replaceable snapshot slot. Maximum 16 accepted sockets, 32 request handlers,
8 streams, 8 KiB headers, and 4 KiB GET-body rejection limit. Writes have 2-second
per-message deadlines, pings 3 seconds; HTTP header/read/write/idle timeouts are
5/10/10/60 seconds. HTTP/2 and compression are disabled. Shutdown closes streams
and drains HTTP for up to 5 seconds. No request token, response body, or secret
is logged by the application.

## M3.1 enrollment extension (agent 0.4.0)

Telemetry API v1 is unchanged. The sole exception to bearer authentication is
`POST /api/v1/enroll`: it consumes a short-lived session created by the explicit
**local** `decklined pair` command. It cannot create sessions, list clients, change
configuration or revoke anyone. These administrative operations remain local.

Request: `Content-Type: application/json` (optional `charset=utf-8`), no Origin, query or redirects, maximum
2048 bytes, exactly `agentId`, `sessionId`, `secret`, `clientName`. Unknown fields,
trailing JSON, invalid names and oversized bodies are rejected. Client names are
1–64 UTF-8 bytes without controls. An unavailable, expired, canceled, consumed or
invalid session returns 409 `enrollment_rejected`. Invalid JSON returns 400;
non-POST returns 405; shared IP failure/concurrency budgets also apply.

Success is 201 with `agentId`, `clientId`, `token`, `enrolledAt` (Unix milliseconds).
The token has 32 random bytes, URL-safe base64 without padding (43 characters).
This response is the **only** time it is returned. Client IDs have 16 random bytes
(22 base64url characters); the ID is public metadata, not an authentication secret.
The agent stores only SHA-256 token hashes. Maximum 32 clients, four live sessions.
Every registry operation is serialized across processes with a private flock;
updates use 0600 temporary files, fsync and atomic rename. Secrets are compared in
constant time. Sessions contain only secret hashes, last 120 seconds, and are
atomically removed when the client hash is committed. They are scoped to this
installation's stable ID and this enrollment operation. A lost response cannot
be retrieved or redeemed again: inspect `clients list`, revoke the orphan client
locally if needed, and explicitly generate another QR.

Revocation invalidates new requests immediately and checks existing WSS at least
once a second, even without telemetry publication. Close code is 1008. Other
client hashes and streams are unaffected. Legacy `token.sha256` continues to
work separately; `rotate-token` / `revoke-token` affect only shared legacy access.

### QR format 1

UTF-8 JSON, maximum 4096 bytes; no URL handler or third-party service is involved.
The following **nonfunctional schema illustration** deliberately omits secrets:

```json
{
  "protocol": "deckline-pair",
  "version": 1,
  "agentId": "<32 lowercase hex characters>",
  "name": "My computer",
  "endpoints": [{"url":"https://<configured IP>:<port>/","label":"Direct","transport":"direct"}],
  "fingerprint": "<64 uppercase SHA-256 hex characters>",
  "sessionId": "<22 base64url characters>",
  "secret": "<43 base64url characters; short-lived, single-use>",
  "expiresAt": 0
}
```

Android rejects duplicate/unknown keys, unsupported versions, expired or implausibly
future expiry, malformed/bounded fields and non-direct endpoints. It validates
HTTPS address syntax without DNS during parsing. No userinfo, query, fragments,
non-root paths, wildcard or multicast addresses. Name/endpoint labels and endpoint
count are bounded. The agent currently advertises the one endpoint explicitly
selected by `pair --endpoint`, which must be among its configured listeners.
Additional trusted endpoints are verified separately in Android.

Only a QR obtained from the user's own terminal is an authorized trust bootstrap:
anyone obtaining a live QR may race to redeem it. The user reviews the name and
stable ID, then confirms. Android inspects the certificate without HTTP, checks
validity and hostname/IP SAN, compares its SHA-256 digest with the QR, then pins
that exact certificate for the enrollment POST. Redirects and automatic retries
are disabled. The enrollment response ID and subsequent authenticated info ID
must match. The encrypted credential is persisted before successful pairing is
reported. Failures after issuance report the nonsecret client ID for local
revocation. An interrupted/lost response needs explicit re-enrollment; never put
its secret in a URL, command argument, report, screenshot, log or source file.

### Identity and transport boundaries

- Android device UUID: local workspace parent, preserved during explicit re-pair.
- Agent ID: random persistent installation identity, independent of addresses.
- TLS identity: explicitly trusted certificate and its SANs, separate from agent ID.
- Client ID: one independent enrolled client; public local revocation handle.
- Endpoint: host/port/label/order/direct transport, separately verified.
- Credential: per-client secret with a certificate pin and encrypted endpoint allow-list.

New Android AES-GCM records are version 2. Their AAD includes the local UUID,
primary canonical endpoint and authenticated header containing remote ID and
certificate digest. Tokens, client ID and authorized endpoint list are encrypted.
Version 1 records retain the exact original UUID+endpoint AAD and remain usable;
they upgrade on explicit re-pair or endpoint verification, not by silently
changing associations. Missing/corrupt keys require re-pairing and retain Room
workspace data. Room schema 2 migration preserves all original IDs/config JSON
and adds nullable metadata plus unverified endpoint rows. DataStore remembers
the last dashboard independently for each device. Secrets remain excluded from
backup and transfer.

Only explicitly verified, encrypted allow-listed direct endpoints are attempted,
in preferred order, at most eight per pass. TLS/identity/authentication failures
stop fallback; only reachability failures permit another endpoint. Foreground
retry uses the existing bounded backoff. Unselected devices are not polled.
Transport choice is kept separate from workspace identity and credential storage.
A future relay implementation must preserve an authenticated end-to-end session
and keep credentials/commands opaque to the broker using reviewed standard
protocols. No relay transport, custom cryptographic handshake or WAN support is
implemented or approved here; M3.2 requires its own security review.
