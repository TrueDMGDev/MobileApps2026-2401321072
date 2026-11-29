# decklined

Regular-user Linux telemetry agent, version 0.3.0. Build from this directory:

```sh
go build -o ./bin/decklined ./cmd/decklined
./bin/decklined --help
./bin/decklined --check-config
```

No listener starts implicitly. Provision locally in your own private terminal:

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
`$XDG_CONFIG_HOME/deckline` or `~/.config/deckline`. Changing the saved address must
also preserve certificate SAN coverage. Use a new profile to provision a different
LAN identity, then re-pair Android. Never bind wildcard addresses; the configuration
validator rejects them. Explicit LAN exposure does not make this a WAN service.
Do not forward ports or disable firewall/TLS checks.

Provisioning creates an ECDSA P-256 self-signed certificate, private key, stable ID,
and a 32-byte cryptographically random URL-safe token. State directories are 0700;
files are 0600, owner checked, and symbolic links/special files are rejected.
Certificates last one year and cover localhost, loopback, and the explicit LAN IP.
The full SHA-256 fingerprint and token appear only on explicit provisioning/rotation.
Keep the token out of logs, screenshots, shell arguments, Git and chat. The agent
persists only its SHA-256 hash. Compare the entire local fingerprint with Android
before entering the token; a network-provided fingerprint alone proves no identity.

```sh
./bin/decklined rotate-token  # invalidates the old token; shows the new one locally
./bin/decklined revoke-token  # disables authentication until local rotation
```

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
