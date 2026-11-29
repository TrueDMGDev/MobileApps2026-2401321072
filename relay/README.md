# Deckline Relay

A regular-user, self-hosted opaque WSS broker for Deckline 0.5.1. Application traffic retains
end-to-end agent TLS, exact certificate pinning, SAN verification and independent client
credentials. Read [PROTOCOL.md](PROTOCOL.md) before provisioning. No account service is required.

## Recommended registration: operator invitations

After the operator has configured the relay, use `deckline-relay invite --config FILE
--name Desktop` in a private terminal. Privately copy the `DLI1:` invitation to the
agent and run `decklined relay connect`. This replaces registration-bundle transfer
for normal onboarding. See [complete onboarding](../agent/ONBOARDING.md),
[invitation protocol](PROTOCOL.md#operator-invitations-and-recovery) and the
[manual upgrade procedure](packaging/UPGRADE.md). No public unrestricted registration
or web administration service is provided.

```sh
deckline-relay invitations list --config /absolute/private/config.json
deckline-relay invitations revoke --config /absolute/private/config.json --id INVITATION_ID
```

Creation/revocation is recognized by a running relay without restarting it. Canceling
an invitation/receipt does not revoke an already issued route; use `revoke --route`.
No invitation or recovery plaintext is retained in the relay registry.

## Build and configure

From the repository root, with Go 1.27.4:

```sh
cd relay
go test ./...
go vet ./...
go build -trimpath -o /tmp/deckline-relay ./cmd/deckline-relay
/tmp/deckline-relay init --config /absolute/private/directory/config.json
```

`init` creates a private directory, 0600 configuration and an empty hashed registry. It defaults
to `127.0.0.1:8787`, reverse-proxy mode and a nonoperational example public URL. Edit the JSON
locally before serving. No environment variables carry credentials. Relative registry paths,
URL paths/queries/userinfo, zero ports, unknown fields/versions and excessive limits are rejected.
Use `packaging/config.example.json` as a sanitized reference. Config and registry directories
must be private (0700); files 0600. Run as their owner. Symlink final files are rejected.

```sh
/tmp/deckline-relay register --config /absolute/private/directory/config.json \
  --name 'Home desktop' --out /absolute/private/directory/desktop-registration.json
/tmp/deckline-relay serve --config /absolute/private/directory/config.json
```

The CLI prints only the route, writing plaintext registration credentials exclusively to the
new 0600 bundle. Transfer that bundle privately to the computer running decklined. Never paste
it in chat, commit it or put it in a URL. It contains no agent application bearer token or TLS key.

On that computer, stop its agent, then run:

```sh
decklined relay configure --state-dir /absolute/agent/state \
  --registration-file /absolute/private/desktop-registration.json \
  --destination 127.0.0.1:8443
decklined relay status --state-dir /absolute/agent/state
decklined serve --state-dir /absolute/agent/state
```

The destination **must** be one of that agent's configured concrete API listeners, including
its port. Use its actual address rather than assuming the example. No new inbound port is
opened for relay connectivity. Logs show connecting/registered/unavailable/stopped without
secrets; `relay status` shows redacted configuration and current connector state through the
private local control socket when the agent is running; otherwise live state is unverified. Direct API service
and telemetry collection continue when the relay is down. A changed listener configuration
requires updating the locally restricted relay destination as well.

Generate a fresh QR in a private interactive terminal while `serve` runs:

```sh
decklined pair --state-dir /absolute/agent/state --endpoint https://127.0.0.1:8443
```

With relay configured this emits compact QR v2 (`DLP2:` + base64url zlib JSON). Both encoded
and inflated payloads are capped at 4096 bytes. The terminal reports the actual minimum column
width; keep the entire QR and quiet zone visible, with square pixels and no wrapping. The QR
expires after 120 seconds, is single-use, and Ctrl+C cancels it. Do not photograph or record it.
`--direct-only` emits the compatible original JSON v1. Old direct QR codes remain supported.

Android: Devices → Add device → Scan QR code. Review agent ID, relay origin/route and logical
TLS identity, then confirm. For an existing device use Connection → Scan QR code (or Endpoints
→ Add or verify relay using QR), and explicitly confirm re-pairing the same profile. This
preserves its local UUID/dashboards/widgets and replaces its independent application credential;
the old credential remains valid at the agent until explicitly revoked with `clients revoke`.
A different agent ID is rejected for an existing trusted profile. A relay change needs a fresh
QR and end-to-end certificate + authenticated agent-ID verification. Remove old relay entries
in Endpoints. Admission is encrypted with the application credential, never stored in Room.

Automatic mode tries at most two verified direct endpoints with 1.5-second TCP / 3-second
request budgets when a verified relay is available, then relay candidates. Security, authentication
and API incompatibility failures stop fallback. Direct only and Relay only are selectable in
Connection preference. Without LAN permission Automatic uses only verified relay candidates;
public relay operations need Internet permission, while Android still enforces permission for
private relay hosts. A foreground default-network change is debounced 750 ms and reevaluated at
most once per 10 seconds. There is one selected-device monitoring session and no background
service. Manual Disconnect suppresses auto-reconnect until explicit Connect for that profile.

## Operator revocation, backup and restoration

```sh
/tmp/deckline-relay revoke --config /absolute/private/directory/config.json --route ROUTE_ID
```

This closes that registration's control and data connections within about one second. Other
routes remain independent. It does not revoke application clients; use decklined's existing
`clients revoke CLIENT_ID`. Only invitation-gated HTTPS redemption is exposed. There is no public list/revoke
or unrestricted registration API.

Stop the relay before copying its config and registry to a protected backup. Back up direct TLS
keys privately if used, and agent-side registration bundles separately. Registry hashes cannot
recover lost plaintext credentials: revoke/re-register and explicitly reverify affected phones.
Restore owned 0700 directories and 0600 files, preserve the configured public origin and verify
TLS before restarting. Active sessions are intentionally not restored. Do not back up live QR
sessions, telemetry or tunnel traffic. Operator-local filesystem compromise can steal agent-side
bundles; protect the host and backups.

## TLS / reverse proxy

`mode: "tls"` serves HTTPS using `certificate` and `privateKey` paths (normal certificate chain).
`mode: "reverse-proxy"` serves cleartext WSS upgrade traffic **only on a protected internal link**.
Default loopback is suitable for a proxy on the same host. A broader concrete container/LXC IP
must be an explicit operator choice, restricted to the reverse proxy by network ACL/firewall.
Do not expose 8787 publicly or put it behind an untrusted shared network. End-to-end agent TLS
still protects inner traffic, but the internal link exposes relay admission/registration headers.

The relay deliberately ignores all forwarded IP headers. Rate limits use the actual TCP peer;
behind NPM that means a shared proxy-wide source bucket (default 30/minute, configurable to 120).
Do not add blind X-Forwarded-For trust to evade this limit. Restrict the internal listener to NPM;
if another trusted-proxy policy is added later, it must validate source CIDRs and header overwrite.

NPM: create a Proxy Host for your owned hostname, forward HTTP to the protected LXC IP:8787,
enable WebSocket support, request a valid public TLS certificate and force SSL. Disable proxy
caching and add these Advanced directives (review generated Nginx config for duplicate settings):

```nginx
proxy_read_timeout 90s;
proxy_send_timeout 90s;
proxy_connect_timeout 10s;
proxy_buffering off;
```

NPM's WebSocket switch must forward HTTP/1.1 `Upgrade` and `Connection` headers. Expose only
`/relay/v1/…`, `/healthz`, `/readyz` on a dedicated hostname; no agent API, Unix socket or other
internal service. Keep NPM administration private. Never add Authorization headers or bodies to proxy logs;
ordinary path logs may reveal nonsecret relay route identifiers. Readiness means the registry can be read,
not that any particular desktop is online. Health responses contain no identities.

See [packaging/MANUAL-LXC.md](packaging/MANUAL-LXC.md) for proposed manual Proxmox/NPM steps,
and the optional service and Docker/Compose examples. Nothing is installed automatically.

## Configuration reference

All fields are JSON, version 1: `listen`, `publicUrl`, `mode`, optional `certificate`/`privateKey`,
absolute `registry`, `maxRegistrations` (1–1024), `maxAgents` (1–128), `maxSessions` (1–256),
`perRoute` (1–16, at most maxSessions), `requestsPerMinute` (1–120), `pendingSeconds` (1–15),
`idleSeconds` (10–120), `bytesPerSecond` (16384–1048576 per direction), and `log` (`errors` only).
The service logs lifecycle/failures without per-request credentials, routes, frames or payloads.
See protocol documentation for memory/queue, connection and bandwidth bounds.

The optional Compose example publishes no host port. Initialize its state as UID/GID 10001,
set the registry path to `/state/registry.json` and choose an explicit internal bind reachable
only by the proxy (an explicit container wildcard bind is appropriate only on that dedicated
protected network). Default loopback will not accept traffic from another container. Docker
image build and systemd/LXC installation are separate operator verification steps; source and
binary tests do not claim those deployment paths have been exercised.

## Reproduce controlled Android integration

The source-only `testfixture/` command is deliberately loopback-only, generates ephemeral test
certificates and runs the **production** broker/connector against isolated HTTPS/WSS fixtures.
It writes private `fixture.json` metadata to a newly created 0700 directory, never real credentials.
It includes a second route terminating at a different certificate to test malicious substitution.
Do not deploy this fixture or trust its CA outside tests.

```sh
go run ./testfixture /tmp/deckline-new-fixture
```

Use emulator-only ADB reverse for 18446 and opt-in `M32TransportTest` with `m32Fixture=true`
and a base64 `fixture` argument containing that private test metadata. The test additionally
requires an emulator fingerprint/model. It injects test CA trust only into the explicit client
instances it constructs. Production has no trust-override preference or imported-CA setting.
`RelayTransportSpikeTest` is a separate opt-in pre-implementation spike harness; it requires its
own documented private fixture and is excluded from ordinary instrumentation. Neither fixture
nor ADB reverse is evidence of public/mobile-data acceptance.
