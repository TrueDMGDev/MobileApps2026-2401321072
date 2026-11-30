# decklined

Regular-user Linux telemetry, locally authorized actions and native multimedia/audio agent, version 0.7.0. Build from this directory:

```sh
go build -o ./bin/decklined ./cmd/decklined
./bin/decklined --help
./bin/decklined --check-config
```

Start with the [onboarding and complete CLI guide](ONBOARDING.md). Recommended setup:

```sh
./bin/decklined setup
./bin/decklined doctor --offline
./bin/decklined serve
```

No listener starts implicitly. Advanced compatible provisioning:

```sh
./bin/decklined init --name 'My computer'
./bin/decklined fingerprint
./bin/decklined serve
```

The default is `127.0.0.1:8765`. For an explicitly approved private LAN connection,
choose the computer's actual numeric interface address and a free port:

```sh
./bin/decklined init --name 'My computer' --listen 192.168.1.10:8765 --interface eth0
./bin/decklined serve
```

`init` refuses to overwrite existing state. Each command accepts `--state-dir PATH`
for a separate, private profile; otherwise state is under
`$XDG_CONFIG_HOME/deckline` or `~/.config/deckline`. Changing an address does not change the installation identity. Explicitly stop the
agent, run `configure --name 'My computer' --listen NEW_IP:PORT --interface INTERFACE`,
and restart `serve`. This preserves the stable ID and client hashes but replaces
the certificate, so Android must explicitly re-pair its trust. Never edit certificate
verification or bypass SAN checks. `init` and `configure` optionally accept up to
three repeatable `--also-listen IP:PORT` concrete addresses. All share one identity,
client registry and certificate with the corresponding IP SANs. Loopback defaults
remain unchanged; no wildcard/public listening default or automatic exposure.
Do not forward ports or disable firewall/TLS checks.

Provisioning creates an ECDSA P-256 self-signed certificate, private key, stable ID,
and a 32-byte cryptographically random URL-safe token. State directories are 0700;
files are 0600, owner checked, and symbolic links/special files are rejected.
Certificates last one year and cover localhost, loopback, and the explicit LAN IP.
The full SHA-256 fingerprint is public. Legacy tokens require explicit
`--show-legacy-token` in a private terminal; `init` otherwise disables legacy access.
Keep the token out of logs, screenshots, shell arguments, Git and chat. The agent
persists only its SHA-256 hash. Compare the entire local fingerprint with Android
before entering the token; a network-provided fingerprint alone proves no identity.

```sh
./bin/decklined rotate-token --show-legacy-token  # private terminal only
./bin/decklined revoke-token  # disables legacy shared access only
```

## QR enrollment and independently revocable clients

Start the explicitly configured agent, then in your own **private interactive
terminal**, run (adapt the address and state directory to your provisioned state):

```sh
./bin/decklined pair
```

With no endpoint argument, the configured primary listener is selected automatically.
`--endpoint https://IP:PORT` remains an optional override for another configured listener.
IPv6 and additional listeners retain certificate/SAN validation. The updated CLI also
resolves the default before contacting an older running 0.5.1 agent.

The protected local Unix socket verifies that the agent is running with that state.
The terminal displays a QR for 120 seconds and refuses redirected output. Maximize
or zoom out the terminal so the entire symbol and white quiet zone fit. Do not
record/share the terminal or active QR. Anyone who obtains it may redeem it.
Ctrl+C cancels the session and removes the visible QR; expiry also invalidates it.
Scan in Android: Devices → Add device → Scan QR code → review name/ID → Confirm
enrollment. Grant camera and LAN permissions yourself. CameraX + offline ZXing
works without Play Services; frames are never saved or uploaded. Scanner and
manual pairing windows use FLAG_SECURE. No permanent token is typed for QR pairing.

```sh
./bin/decklined clients list
./bin/decklined clients revoke CLIENT_ID
```

Names, enrollment time and public IDs are listed, never hashes or tokens. Revocation
rejects new authentication and closes only that client's WSS within about one
second. At most 32 independent clients and four live QR sessions are allowed.
Use `--state-dir PATH` with each command when using a nondefault state.

Existing M2 tokens remain valid as **legacy shared access**; they are not independently
revocable per phone. Explicitly scan a new QR and confirm replacement of the existing
local profile, retaining its dashboards/widgets. Verify the new individual connection,
then revoke the legacy token locally with `revoke-token` only when all legacy clients
have migrated. That command deliberately affects every client sharing the old token.
Local Android Unpair/Delete removes local credentials and explains which workspace
records survive; it does not revoke any credential on the agent. Lost enrollment
responses or Android secure-storage failures require `clients list`, revocation of
the orphan public client ID, and a fresh QR; never retry a consumed code.

Devices → Connection endpoints adds a label/host/port and verifies existing certificate
trust and authenticated agent identity before saving. The certificate must already
cover that host/IP. A preferred endpoint affects connection order; security failures
stop fallback. A primary endpoint edit invalidates local pairing, preserving dashboards
and widgets, and requires explicit re-pairing. A secondary endpoint can be removed
independently. Unknown/unselected devices are not shown as currently online.

Normal startup logs address/version/fingerprint, never the token. SIGINT/SIGTERM
stops the service. The optional `packaging/decklined.service` is an uninstalled
**user** unit template for a manually installed `~/.local/bin/decklined`; review its
paths before using it. No service is installed or enabled automatically.

## Providers

CPU utilization uses /proc/stat deltas excluding duplicate guest counters. RAM uses
/proc/meminfo MemAvailable. CPU temperatures prefer explicitly labelled Tdie, then
Tctl, then Intel package temperature. Unsupported readings remain null.

AMD GPUs use unprivileged DRM/sysfs vendor/device, gpu_busy_percent, labelled hwmon
edge/junction temperatures, and VRAM counters. Stable IDs are `pci-0000:03:00.0`.
An optional nvidia-smi provider runs only if already installed, with a 700 ms timeout
and 16 KiB output limit; it is never installed by Deckline. It is fixture-tested,
but NVIDIA physical hardware acceptance is separate from AMD host acceptance.

Network rates use one explicitly selected interface, or the lowest-metric physical
default-route interface with a sysfs device. Loopback and virtual interfaces are
not aggregated. VPN/bridge-only routing may require explicit interface selection;
missing access yields null rates. No privileges or hardware tuning are required.

See [API.md](API.md) for the exact HTTPS/WSS contract, limits and nullable fields.

```sh
gofmt -l .
CGO_ENABLED=0 go test ./...
CGO_ENABLED=0 go test -cover ./...
CGO_ENABLED=0 go vet ./...
go build ./cmd/decklined
```

CI retains `go test -race`; SteamOS may lack the C headers needed to run it locally.
Do not install system packages or change the immutable filesystem to bypass that.

## Optional relay (M3.2)

See [secure onboarding](ONBOARDING.md) for operator invitations and stdin redemption.
The advanced [relay setup](../relay/README.md) retains local operator registration, protected bundle transfer,
agent configuration, QR v2 enrollment and direct/relay selection. Configuration never opens a
new agent inbound port. The connector starts only after this process owns its configured API
listeners, reconnects with jittered backoff and leaves local telemetry independent of the relay.
The relay cannot terminate agent TLS or issue operational client credentials. `pair --direct-only`
retains QR v1 compatibility. [Protocol and limits](../relay/PROTOCOL.md) and [manual LXC/NPM
instructions](../relay/packaging/MANUAL-LXC.md) distinguish implementation from public deployment.
Build agent and relay from the same checkout because agent/go.mod uses a local module replace.

## M3.3 actions

[Action management and security](ACTIONS.md) documents local definitions, independent
client grants, Linux backend support, resource limits and manual upgrade. New actions
start disabled; existing clients retain telemetry without action permission. Use
`actions add/list/discover/show/edit/enable/disable/remove` and
`clients permissions/grant/revoke-permission`. Policy changes apply live under a
private file lock. No remote action-management or shell API is exposed. The existing
relay 0.5.1 protocol remains compatible and needs no upgrade for action transport.

## Multimedia and audio

M3.4 adds native MPRIS playback and structured PulseAudio/PipeWire-compatible mixer
controls with independent, initially empty, client grants. See [MEDIA.md](MEDIA.md)
for setup, permissions, widget workflows, identity/restart semantics, safety limits,
read-only diagnostics and owner-assisted real-backend acceptance. Pairing and the
0.5.1 relay transport remain unchanged. No audio capture, remote shell, arbitrary
D-Bus methods or permission-granting network endpoint is added.
