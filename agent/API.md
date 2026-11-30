# Deckline API v1 (through M3.4)

Telemetry, locally authorized short-lived enrollment and explicitly granted actions
and structured media/audio controls are implemented. There is no remote shell or
configuration-write endpoint.
API version is the integer `1`;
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
  `os`, `cpuModel`, `capabilities` (`telemetry`, `telemetry.stream`, `actions.v1`, `media.v1`, `audio.v1` in agent 0.7.0), `gpus`,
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
selected automatically from the configured primary listener by `pair`. An optional
`pair --endpoint https://IP:PORT` override must match a configured listener exactly.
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

Android AES-GCM version-2 records retain their original AAD with the local UUID,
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
Deckline 0.5.0 adds relay protocol 1 without changing inner application API v1.
The broker carries opaque agent TLS; application headers/credentials and enrollment
secrets remain inside it. See [relay protocol](../relay/PROTOCOL.md).

## M3.2: relay transport and QR format 2

The HTTPS/WSS API above is unchanged. The agent's optional outbound connector forwards only
to its explicitly configured own API listener, after successful listener startup. Local operation
continues during relay failure. No remote message supplies a forwarding destination.
`decklined relay configure --registration-file PRIVATE_FILE --destination CONFIGURED_IP:PORT`
requires the agent to be stopped; its stable identity, certificate and client registry are retained.
`relay status` reports configuration, while `serve` reports connecting/registered/unavailable.
Registration credentials never enter QR, Android, application REST or telemetry.

With relay configured, local `pair` emits `DLP2:` followed by unpadded base64url of zlib UTF-8
JSON. Encoded and inflated payloads are capped at 4096 bytes; dictionaries, trailing compressed
bytes, duplicate/unknown fields and invalid types are rejected. Format 2 contains all format-1
fields with `version: 2`, plus `tlsEndpoint` (one of the advertised HTTPS endpoints, with a SAN
covered by the same certificate) and `relay: {url, route, admission}`. URL is an HTTPS origin,
route is 22 base64url characters, admission 43. No permanent application token, private key,
agent-registration credential or command appears. `--direct-only` emits the original format 1.
Expiry and one-use redemption remain agent-side, 120 seconds. The local control request accepts
optional `directOnly: true`; the private Unix socket remains inaccessible over the relay.

Android reviews the relay origin/route alongside agent identity before networking. Enrollment
uses the relay deterministically, validates inner certificate/SAN/fingerprint without HTTP, then
sends the single-use secret inside the pinned TLS session. Authenticated info must match agent
ID. An existing profile needs explicit replacement confirmation and the same agent ID; workspace
UUID remains fixed. Fresh enrollment replaces that profile's independent operational credential;
its old client remains valid until explicitly revoked by the user. Removing a relay endpoint
removes its encrypted admission association but does not revoke other clients or registrations.

Room schema 3 adds nonsecret relay endpoints and an Automatic/Direct/Relay preference, with
explicit 1→2 and 2→3 migrations. New encrypted records are version 3: AAD is the UTF-8 prefix
`v3|LOCAL_UUID|CANONICAL_PRIMARY|` followed by the authenticated ID/trust header. Relay URL,
route, logical endpoint, local endpoint ID and admission are encrypted together. Both verified
Room metadata and the exact encrypted allow-list must match before forwarding credentials.
Version 1 and 2 records are read with their original AAD and are not silently rewritten.
A failed read retains encrypted bytes for recovery while denying authentication; explicit Unpair,
profile deletion or primary endpoint changes still erase only the corresponding local credential.
No tokens or admissions enter Room/DataStore, logs, URLs or backups.

## M3.3 actions capability (agent 0.6.0)

`actions.v1` is additive to API v1. Old clients keep existing telemetry/enrollment;
Android checks the capability before making action requests. The relay stays at
protocol 1 and is not an application authorization authority. HTTPS/WSS trust,
Origin rejection, authentication and no-store rules apply on direct and relay paths.
Only independently enrolled clients with explicit **local** exact-ID grants qualify;
legacy telemetry tokens receive 403. The same principal/grant is checked on every
execution/status request and on idempotent duplicates. No automatic inherited grants.

| Method/path | Request/result |
|---|---|
| GET `/api/v1/actions` | `{"actions":[metadata...]}` containing granted actions only; no grants → 403 |
| GET `/api/v1/actions/{id}` | One granted metadata record; absent resource → 404 |
| POST `/api/v1/actions/{id}/confirmations` | `{"requestId":"UUID"}` → 201 `{token,expiresAt}` |
| POST `/api/v1/actions/{id}/execute` | `{"requestId":"UUID","confirmation":"optional token"}` → 202 execution |
| GET `/api/v1/executions/{id}` | 200 execution owned by that principal with a current grant |

Metadata fields: `id`, `name`, `description`, `type`, optional `icon`, `enabled`,
`confirmation`, `availability`, `timeoutSeconds`. IDs use 1–64 ASCII alphanumeric,
dot, underscore or hyphen (definitions reject `.` and `..`). Types are `command`,
`application`, `url`, `shortcut`, `system`. At most 64 actions. Availability is
`available`, `disabled`, or a bounded backend diagnostic such as
`executable_unavailable`, `application_unavailable`, `graphical_session_unavailable`,
`shortcut_backend_unavailable`, `session_backend_unavailable`,
`system_authorization_unavailable`, `privileged_agent_unsupported`,
`invalid_configuration`, `backend_unavailable`. Only `available` enables execution.
No command path, arguments, configured URL/key chord/system operation, environment,
stdout/stderr, token hashes or internal errors appear in discovery or results.

An execution has `id`, `requestId`, `actionId`, `state`, optional sanitized `code`,
`createdAt`, `updatedAt` (Unix milliseconds). Accepted/running are nonterminal;
completed, launched, failed, timed_out, canceled, unknown are terminal. Launched
means a desktop/session helper accepted a request, not that a detached application
finished. Codes are empty or `permission_revoked`, `execution_timeout`,
`execution_interrupted`, `execution_failed`, `agent_restarted`. A successful HTTP
response is not proof of completed execution; poll by execution ID without resending.

POST requires JSON with optional UTF-8 charset, at most 1024 bytes; unknown/duplicate
keys, trailing JSON, malformed canonical lowercase UUID, encoded paths, query strings
and remote command/argument fields fail. GET bodies must be empty. Confirmation
has 32 random bytes (43 base64url characters), expires after 30 seconds and binds
client/action/request. Non-required confirmation requests fail; mismatched/expired/
consumed challenges cannot start a new execution. Already accepted duplicates return
the original execution without requiring a fresh token. There is no remote mutation
or explicit cancellation endpoint in this version; policy/lifecycle cancellation is
managed by the agent.

Errors: 400 `invalid_request`; 403 `action_unauthorized`; 404 `execution_unknown`
or unavailable metadata; 409 `action_disabled`, `confirmation_required`,
`confirmation_not_required`, `request_conflict`; 429 `action_busy` or `action_limited`;
503 `action_unavailable`. Existing 401, 405 and unsupported-route behavior remains.
A missing action manager/older agent returns unsupported/not-found. Messages are
sanitized. Authentication is checked before dispatch.

4 global / 1 per-client running actions, 60 global / 10 per-client new challenges
and executions per minute, 64 challenges and 256 retained executions. A sensitive
action consumes a challenge and an execution budget unit. Deduplication is scoped
to authenticated client+request UUID, with action mismatch rejected, retained for
10 minutes and persisted before launch. Full history rejects instead of evicting
unexpired results. Restart marks accepted/running unknown and never replays. This
is not an exactly-once guarantee beyond retention or across arbitrary crashes.
Android sends one execution POST on its captured authenticated transport, never
falls back/retries after ambiguity, and has no offline command queue. A failed
status read after acceptance is unknown; explicit subsequent activation warns.

The existing private state gains `actions.json`, `executions.json` and `actions.lock`
(0700 directory/0600 files). Registry and history use strict versioned bounded JSON,
private locking, atomic rename and fsync. No identity/client/credential migration is
required. Revocation/disable/delete checks interrupt managed commands approximately
every 250 ms; detached effects cannot be rolled back. See [ACTIONS.md](ACTIONS.md)
for the full threat model, backend limitations and local authorization workflow.

## Media/audio (additive 0.7.0 capabilities)

All routes retain the same authentication, Origin rejection and inner TLS contract.
Only an active independent client with explicit local grants can use them. Legacy
telemetry credentials receive 403. Metadata and control permissions are separate;
see [setup, security, identities and exact limits](MEDIA.md).

| Route | Contract |
|---|---|
| `GET /api/v1/media` | `{players: [...], active: ID-or-empty}`; scoped metadata and authorized controls |
| `GET /api/v1/audio` | `{targets: [...], defaultOutput: ID-or-empty, defaultInput: ID-or-empty}` |
| `POST /api/v1/media/control` | Strict structured operation; 202 receipt |
| `POST /api/v1/audio/control` | Strict structured operation; 202 receipt |
| `GET /api/v1/media/artwork/PLAYER_ID/CONTENT_HASH` | Currently authorized bounded PNG/JPEG, or 404 |

Player fields: `id`, `instance`, `name`, `playback` (Playing/Paused/Stopped),
`title`, `artist`, `album`, opaque `trackId`, nullable `durationMs`, `positionMs`,
`shuffle`, `repeat` (None/Track/Playlist), normalized `volume`, authorized `controls`
and optional opaque `artwork` content hash. No D-Bus address/track path/filesystem
path is returned. At most eight players. Empty selection is an empty string.

Audio targets: `id`, `kind` (output/input/stream), `name`, `volume` (0–100), `mute`,
`amplified`, authorized `controls` (volume/mute/default). Empty default IDs mean
unavailable or not readable by that client. At most 64 targets. Backend numeric
IDs, process command lines and server cookies are never returned.

Control request example (the client generates a fresh canonical UUID):

```json
{"requestId":"00000000-0000-0000-0000-000000000001","target":"OPAQUE_PLAYER_ID","instance":"OPAQUE_INSTANCE_ID","command":"next"}
```

Media commands: `play`, `pause`, `play_pause`, `stop`, `next`, `previous`, `seek`,
`shuffle`, `repeat`, `volume`. Every media request requires the observed instance.
Seek requires `trackId` and integer `positionMs` within observed duration (maximum
seven days); shuffle requires boolean `shuffle`; repeat requires enum `repeat`;
volume requires finite normalized `volume`. Audio commands: `volume` + number,
`mute` + explicit boolean, or `default` without a value. Unrelated/extra fields,
unknown/duplicate JSON keys, unsafe IDs, queries, encoded paths, extra bodies and
unsupported types are rejected. Requests are at most 1024 bytes and JSON state
responses at most 65536 bytes. Artwork is a separate authenticated bounded response.

202 receipt: `{requestId: UUID, status: CODE}`. `accepted` means backend invocation,
not confirmed effect; refresh state. Dispatched failures may return a receipt with
`unsupported`, `player_unavailable`, `target_unavailable`, `permission_denied`,
`backend_failure`, `backend_unavailable`, `stale_target` or `unknown_outcome`.
Admission/validation errors use `error.code`: 400 invalid_request, 403
permission_denied, 404 unavailable, 409 unsupported/stale_target/request_conflict,
429 control_busy/control_limited, 503 backend failure/unavailable. Methods outside
GET/POST return 405. Error messages never contain raw helper/D-Bus diagnostics.

Deduplication is shared by both transports and domains: client + request UUID, with
a digest of the complete domain/payload; mismatched reuse conflicts. The agent
persists an unknown receipt before invocation, retains up to 256 for ten minutes,
and never replays after restart. Reauthorization precedes duplicate delivery. A
closed/replaced target may be rejected even if an earlier receipt remains. After
retention expiry a UUID is no longer protected; clients must never deliberately
reuse it. Android sends once, cancels/invalidates old contexts, and never retries
an ambiguous POST through another transport or queues offline operations.
