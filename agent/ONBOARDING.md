# Deckline 0.6.0 onboarding and CLI

The relay is optional. A regular Linux desktop user can configure and run an agent
without internet, an account, SSH or a relay. Nothing installs a service or changes
firewall, routing or VPN settings automatically. Build agent and relay from the
same checkout (`agent/go.mod` has a local module replacement).

## Local-only

Build from `agent/` with Go 1.27.4:

```sh
go build -trimpath -o /tmp/decklined ./cmd/decklined
/tmp/decklined setup
/tmp/decklined doctor --offline
/tmp/decklined serve
```

The wizard defaults to the hostname, loopback and port 8765. It lists actual up
interfaces and their unicast addresses. For direct phone access, explicitly choose
the private LAN interface/address; loopback alone is intentionally inaccessible
from a phone. Review the summary before typing `yes`. No wildcard bind is allowed.
Use another private terminal while `serve` runs:

```sh
/tmp/decklined pair
```

`pair` selects the configured primary listener automatically, including IPv6. Use
`--endpoint https://IP:PORT` only to choose a different already-provisioned listener.
`--state-dir` and `--direct-only` remain available. If all four enrollment slots
are occupied, cancel a live pair command or wait up to 120 seconds. No unprovisioned
address is selected. Keep the entire terminal QR
visible. Android: Devices → Add device → Scan QR code → review identity → enroll.
Handle camera/LAN permission prompts yourself. A QR is single-use, expires in 120s,
and Ctrl+C cancels it. Never record the QR or pairing windows.

Headless local configuration (no network request is made by setup):

```sh
decklined setup --non-interactive --name 'Desktop' \
  --listen 192.168.1.10:8765 --interface eth0 --state-dir /absolute/private/state
decklined config validate --state-dir /absolute/private/state
```

Every agent command accepts `--state-dir`; otherwise use `$XDG_CONFIG_HOME/deckline`
or `~/.config/deckline`. Supply config flags before positional keys. The legacy revocation syntax is
`clients revoke CLIENT_ID --state-dir DIR` (ID before flags). State is owned by the current user, directories 0700 and files 0600.
Fresh setup stages a complete validated installation and publishes it by rename.
Repeating setup detects existing state and defaults to preserving it. Existing
settings are reviewed, not replaced by setup flags; use `config set` to change them.

## Add a relay

The operator runs this **on the relay host in a private terminal**:

```sh
deckline-relay invite --config /absolute/private/config.json --name 'Desktop'
```

Privately copy the single `DLI1:…` invitation to the computer running the agent.
It is a relay-registration capability, not a phone pairing QR or application token.
No registration credential file, SSH access or JSON editing is needed by the agent
user. The operator can use `--out /private/invitation` for a new 0600 file instead
of a terminal. Invitations expire in five minutes by default (`--ttl 30s` through
`--ttl 15m`); at most 64 outstanding invitations/recovery receipts are retained.

Stop the agent before configuration, then:

```sh
decklined relay connect
decklined relay status
decklined serve
```

Paste the invitation into the masked terminal prompt. Review the canonical HTTPS
origin, then type its entire origin to authorize that relay. The invitation is
strictly versioned and origin-bound. Normal HTTPS hostname/CA validation precedes
secret transmission; all redirects are refused. Do not disable certificate checks.
The relay cannot be silently changed by a redirect or an invitation for another origin.

Automation uses a private invitation file or one line on standard input, never a
raw secret argument. Explicitly authorize the exact nonsecret canonical origin:

```sh
decklined relay connect --state-dir /absolute/private/state \
  --invitation-file - --accept-relay https://relay.example.org
```

Feed the invitation privately on stdin; do not put it in a shell command, history,
environment variable or log. A secret manager may supply stdin. `--invitation-file`
also accepts a protected 0600 regular file. `setup --non-interactive --mode remote`
requires both `--invitation-file` and `--accept-relay`. The interactive setup wizard
offers retry, another relay, or explicitly continuing local-only after failure.
Continuing local-only disables a previous relay but retains its credentials.

Before the first request the agent durably saves an independent 256-bit recovery
secret. If the response is lost, retry without a new invitation:

```sh
decklined relay connect --resume
```

Recovery lasts ten minutes after the first successful redemption, even if the
original invitation expires in the meantime. The same pending recovery secret is
required; a spent invitation alone cannot retrieve credentials or create a second
registration. Successful saving removes pending secrets. If the pending secret is
lost/expired, ask the operator to revoke the orphan route and issue a fresh invite.
Choosing another relay discards pending recovery; an already issued orphan route
may still need operator revocation. Existing relay settings survive failed replacement.

## Existing phone and relay migration

Connect/reconnect/change relay while the agent is stopped, then restart it. Identity,
certificate, listener settings, legacy hashes and independent clients stay intact.
The new relay receives only its own invitation/recovery request, never old relay or
agent application credentials. The old operator registration is not automatically
revoked; ask its administrator to revoke the old route when migration is complete.

Existing authenticated clients do **not** automatically learn a new relay. Use the
existing explicit secure re-pairing path: generate a fresh QR, open the existing
Android profile → Connection → Scan QR code (or Endpoints → add/verify relay), review
the same agent ID and new relay, then confirm. This preserves local UUID, dashboards,
widgets and preferences. A different agent ID is rejected. Remove retired relay
entries in Endpoints. Re-pairing issues a new application client credential; revoke
the superseded public client ID with `clients revoke` after verifying the new one.
The relay invitation cannot enroll an Android client or authorize the inner API.

```sh
decklined relay disconnect    # disable only; keep credentials
decklined relay reconnect     # enable the same configured registration
decklined relay disconnect --forget  # explicit local deletion, NOT remote revocation
```

Restart `serve` after each change. The stopped-agent lock rejects configuration
writes while serving. Direct LAN remains available during relay outages or remote
revocation; disabled relays are omitted from new pairing QRs. Use `pair --direct-only`
for original QR v1. Enabled relays use the unchanged compact QR v2 format.

## Command reference

| Command | Purpose |
|---|---|
| `setup [--non-interactive] [--mode local\|remote]` | Fresh provisioning or existing installation review |
| `config show` | Redacted settings, public identity, relay origin/route/enabled state |
| `config get --state-dir DIR name` | Read `name`, `listen`, `interface` or `also-listen` |
| `config set --state-dir DIR name 'New name'` | Validate and atomically update a nonsecret setting |
| `config set also-listen '[::1]:8765,127.0.0.1:8766'` | Set up to three additional concrete listeners |
| `config validate` | Check private state, settings, certificate/key/SAN/expiry and relay destination |
| `relay connect [--invitation-file FILE\|-] [--accept-relay ORIGIN]` | Redeem a new invitation, preserving identity |
| `relay connect --resume` | Recover an interrupted redemption |
| `relay disconnect [--forget]` / `relay reconnect` | Disable, explicitly forget, or enable retained credentials |
| `relay status` | Redacted config and live state from the private control socket when running |
| `relay configure --registration-file FILE --destination IP:PORT` | Advanced legacy private bundle import |
| `doctor [--offline]` | Local checks; DNS, routing source, normal HTTPS health/readiness and relay auth |
| `serve` | Run local API, telemetry and optional outbound relay connector |
| `pair [--endpoint URL] [--direct-only]` | Private, expiring phone enrollment QR |
| `clients list` / `clients revoke CLIENT_ID` | Independent application clients and revocation |
| `init` / `fingerprint` / `configure` | Compatible advanced provisioning/trust commands |
| `init --show-legacy-token` / `rotate-token --show-legacy-token` | Explicit legacy token display in a private terminal only |
| `revoke-token` | Revoke shared legacy application access |

`--help` lists flags. New agent operations return 0 success, 1 operational/recovery
failure, 2 usage/invalid command, or 130 canceled masked input. Legacy commands retain
their historical nonzero code 2. Relay operator CLI uses 0 success/2 failure. Scripts
must treat any nonzero result as failure. `init` now redacts by default and disables
unused legacy access; old stored credentials remain readable and unchanged. Explicit
legacy token display cannot be redirected. `rotate-token` without explicit display
authorization refuses to rotate. Normal onboarding uses independent QR enrollment.

`config set` preserves TLS keys/certificate and rejects new IPs outside existing
SANs. Changing name/interface or a covered address/port does not rotate trust. If a
new SAN is required, deliberately use the legacy `configure` command while stopped;
it explicitly replaces the certificate and requires Android trust re-pairing. Retain
the configured relay destination listener, or explicitly forget/reconfigure the relay.
Atomic writes fsync temporary files, rename them and fsync the directory.

Doctor never changes settings, registrations or application files. A stopped-agent
online diagnostic briefly authenticates a control connection, then closes it; it
does not tunnel traffic or enroll a client. When running, the private socket reports
current connector status and avoids a duplicate control. A busy route/capacity error
does not prove successful authentication. `--offline` clearly marks online checks
unverified. Check unexpected source addresses against VPN/subnet routes yourself.

## Optional installation (owner executes after review)

These commands are documentation, not automatically executed:

```sh
install -d "$HOME/.local/bin" "$HOME/.config/systemd/user"
install -m 0755 /tmp/decklined "$HOME/.local/bin/decklined"
install -m 0644 agent/packaging/decklined.service \
  "$HOME/.config/systemd/user/decklined.service"
systemctl --user daemon-reload
systemctl --user enable --now decklined.service
systemctl --user status decklined.service --no-pager
```

Run from the repository root for the service template path. Review `ExecStart` and
add the explicit state directory if using a nondefault one. Never enable lingering
or change system settings automatically. Headless servers can run `serve` under a
dedicated unprivileged system-service account with private owned state and explicit
paths; the owner must install/review that service. Desktop users need no root access.

## Controlled acceptance and public acceptance

From `agent/`, `DECKLINE_CLI_ACCEPTANCE=1 go test -v -run
TestControlledCLIInvitationAcceptance ./cmd/decklined` builds real binaries, creates
two independent local agents, supplies invitations on stdin, performs normal HTTPS
redemption with a process-scoped test CA, verifies authenticated outbound WSS and
live doctor, then stops the processes. Ordinary regression tests also exercise
inner TLS enrollment, REST/WSS, independent revocation and continued direct access.
This is loopback acceptance, not proof of public NPM connectivity or mobile-data pairing.

## Locally authorize action widgets (M3.3)

Pairing grants telemetry, not action execution. After ordinary enrollment, use
`clients list` to identify the phone's independent public ID, configure an action
with `actions add`, inspect and `actions enable --id ID`, then explicitly
`clients grant --client CLIENT_ID --action ID`. Android can refresh and choose that
stable action ID without re-pairing. No automatic grants or production actions are
created during upgrade. See [ACTIONS.md](ACTIONS.md) for the complete CLI, supported
backends, confirmation/revocation semantics and manual acceptance steps.

## Media/audio local permissions (0.7.0)

`decklined media list [--state-dir DIR]` and `decklined audio list [--state-dir DIR]`
are read-only diagnostics in the desktop session. `clients permissions --client ID`
lists action and media/audio grants. `clients grant --client ID --permission PERM
--target TARGET` and `clients revoke-permission` manage the separate media/audio
policy; `--action ID` retains its existing meaning and cannot be combined with
`--permission`. Target defaults to `*`, so explicitly supply an exact discovered ID
when you want a narrow grant. No new access is implicit in enrollment or upgrade.
See [MEDIA.md](MEDIA.md) for all seven permissions and the complete setup/security
contract. The future GUI will reuse these stores; it is not part of this release.
