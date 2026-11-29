# Deckline API v1 (M2)

Only read-only telemetry is implemented. There is no action, media, shell, discovery,
pairing-over-HTTP, or configuration-write endpoint. API version is the integer `1`;
clients reject other versions and ignore additive unknown fields.

Every request requires HTTPS and `Authorization: Bearer <token>`. WSS sends the
same header in its handshake. Tokens in query strings are rejected, as are browser
Origin headers, nonempty GET bodies, and methods other than GET. There are no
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
  code 1008 on the next sample.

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
