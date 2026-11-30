# Decklined 0.6.0 actions

Actions are local capabilities. The phone selects a stable ID; it cannot provide
an executable, arguments, a URL, a key chord or a system operation. Start with an
existing, privately provisioned agent. Nothing below changes its identity,
certificate, enrolled credentials, relay registration or network listeners.

## Local workflow

All commands accept `--state-dir /absolute/private/state`. Omit it for the existing
`$XDG_CONFIG_HOME/deckline` or `~/.config/deckline` installation. Put flags before
positional arguments. Ordinary management needs no JSON editing and takes effect
live; no restart is required. The CLI and running manager share a bounded private
file lock and validated atomic storage. The local Unix pairing/status socket
remains private; no management route is exposed to Android or the relay.

```sh
decklined actions discover
decklined actions add                              # interactive, initially disabled
decklined actions list
decklined actions show --id ACTION_ID              # LOCAL definition including args
decklined actions enable --id ACTION_ID
decklined clients list
decklined clients grant --client CLIENT_ID --action ACTION_ID
decklined clients permissions --client CLIENT_ID
decklined clients revoke-permission --client CLIENT_ID --action ACTION_ID
decklined actions disable --id ACTION_ID
decklined actions remove --id ACTION_ID
```

Use the independent public client ID from `clients list`, never its token. Grants
are exact action IDs, with no wildcard, role inheritance or automatic future
actions. Existing QR clients keep telemetry access and receive **no action grants**.
Legacy shared tokens cannot acquire execution permission; explicitly QR-enroll an
independent client if needed. A relay registration or admission is not an action
principal. Re-pairing is unnecessary for already independent clients.

Example definitions (review local paths/IDs first; adding does not execute them):

```sh
decklined actions add --id browser --name Browser --type application \
  --desktop-id YOUR_INSTALLED_BROWSER.desktop
decklined actions add --id university --name University --type url \
  --url https://example.org/
decklined actions add --id local-task --name 'Local task' --type command \
  --exec /absolute/path/to/reviewed-script --arg 'one literal argument' --timeout 10
decklined actions add --id lock --name Lock --type system --system lock --confirm
decklined actions add --id suspend --name Suspend --type system --system suspend
```

`--enable` explicitly enables a new non-power definition. Suspend/restart/shutdown
must be added disabled, reviewed and separately enabled. They always require
server confirmation. Lock confirmation is configurable. `--timeout` is 1–60 seconds
(default 10); `--description`, `--icon`, `--confirm=true/false`, repeatable `--arg`,
`--shortcut` and `--system lock|suspend|restart|shutdown` are available. Run a command
with `--help` for flags. Interactive command arguments are one literal argument per
line; spaces are preserved and a blank line ends input. Use headless `--arg ''`
for an empty argument. No shell splitting or expansion is performed by Deckline.

```sh
decklined actions edit --id local-task --name 'Renamed task'
decklined actions edit --id local-task --arg 'replacement argument'
decklined actions edit --id local-task --clear-args
```

Metadata-only name/description/icon edits retain IDs and grants. Changes to backend,
parameters, timeout or confirmation **clear all grants** for that action: inspect
and grant again locally. A type change clears old backend fields; changing to a
power operation disables it pending a separate enable. Disable retains grants but
prevents new execution. Remove deletes its grants. Android retains a missing
widget reference and shows it unavailable. `clients revoke CLIENT_ID` revokes the
credential and removes its action grants; other clients remain intact.

## Linux backends

| Type | Implementation and limits |
|---|---|
| `command` | Absolute executable and fixed local argv, regular user, no remote parameters. stdout/stderr go directly to `/dev/null`. Managed process group is killed on timeout/cancellation and remaining group children are cleaned after parent exit. |
| `application` | XDG desktop-entry locations plus Flatpak exports; respects visibility/override rules. `gio launch` interprets the selected installed entry, including its Exec semantics. No custom shell parser. Needs GIO and a graphical session. |
| `url` | Locally configured HTTP/HTTPS URL with no userinfo, through `gio open` and the default handler. No remote URL entry. |
| `shortcut` | Only X11 with an already installed `xdotool`, e.g. `--shortcut ctrl+alt+t`. **Unsupported on KDE Wayland**; no privileged input workaround. |
| `system` | Lock through the session ScreenSaver D-Bus service. Suspend/restart/shutdown through logind after Can* returns `yes`, with interactive authorization disabled. Session/policy dependent; no escalation. |

GIO/session helpers report **launched** (helper accepted the request), not proof
that a browser, application, lock or power transition finished. Managed commands
report completed only for a zero exit status; raw errors and output never cross
the API. Availability is checked before execution and may change immediately
thereafter. A configured missing executable is retained with an unavailable status,
so temporarily missing installations do not require deleting a definition.

SteamOS KDE Wayland support was inspected read-only: GIO, busctl, the ScreenSaver
Lock method and affirmative logind Can* responses were present. This does not prove
actual application, lock or power behavior; these operations were **not executed**
on the owner's desktop. Temporary mock helpers test their argument contracts.
A desktop entry or reviewed script is trusted local code, not sandboxed code.
It can itself launch children, access the user's files or make network requests.
Process-group cleanup cannot recall detached applications or escaped processes.
Do not authorize unreviewed scripts, general-purpose shells or broad launchers.

## Execution and security

Every request requires the enrolled application credential and current exact grant.
Disabled, unavailable, deleted and revoked actions fail closed. Discovery reveals
only granted public metadata, never paths/argv/URLs/environment/output. Metadata
names/descriptions are public to the authorized client; do not put secrets in them.
Identity, TLS certificate/SAN, relay registration, relay admission, enrollment,
telemetry access and action grants remain separate boundaries. Inner pinned TLS
protects action contents from the opaque relay. A compromised authorized phone can
invoke its granted actions; confirmation is an accident guard, not physical presence.
The relay can observe timing/size and deny service, but cannot authorize an action.
Local same-user compromise can modify scripts/state and is outside this boundary.

States: accepted → running → completed/launched/failed/timed_out/canceled. Restart
or ambiguous connection loss may instead yield **unknown**. Permission/client
revocation, disable or deletion checks cancel managed executions within roughly
250 ms plus local storage/cleanup time. Prior side effects and detached processes
cannot be undone. Other clients and the shared telemetry sampler remain independent.

Client UUID request IDs deduplicate within the authenticated client for 10 minutes.
The same ID for another action conflicts. The 256-entry journal is persisted before
launch; accepted/running records load as unknown after restart, without replay.
A full journal rejects new requests instead of evicting unexpired evidence. There
is no exactly-once guarantee across crashes or after retention. A lost response
must never trigger automatic resubmission or a transport switch. Android displays
unknown and asks before a new explicit activation; there is no offline queue.

Confirmation challenges use 32 random bytes, stored only as hashes in memory,
expire after 30 seconds, and bind client/action/request. They are one-use after
durable acceptance; expiry, cross-client/action/request use and replay fail.
Duplicate accepted UUIDs return their existing result without re-execution.

Limits: 64 actions; 32 client grant maps; 256 journal records; 64 live confirmations;
4 concurrent executions, 1 per client; 10 new executions/challenges per client per
minute and 60 globally (confirmed execution uses two budget units). Registry files
are version 1, max 256 KiB, owner-private 0600 in a 0700 state directory. The lock
wait is bounded at 250 ms. Confirmation tokens are never persisted. Existing HTTP,
relay and telemetry resource limits remain in force. Desktop discovery scans at
most 4096 entries, 32 KiB each, returns at most 512 visible entries, and does not
follow directory symlinks; availability can be conservative when limits are hit.

## Android

Connect the intended device. Create/open a dashboard → Add widget → Action →
Choose authorized action. Select a granted action; customize label, icon, accent
and size, then Save. If grants changed locally, use the workspace menu's
**Refresh actions**, or reopen the chooser. Stable IDs are stored in existing
version-1 widget configuration under the device's dashboard. Schema 3, credentials
and preferences need no migration. Existing placeholders can be edited in place.

Press a widget in Dashboard or Deck, outside Edit layout. Feedback distinguishes
pending/running/completed/launched/error/unknown. Server policy controls sensitive
confirmation. Missing grants, unavailable backends, old agents and offline state
have separate labels and disabled controls. Offline editing remains available.
No execution is retried after backgrounding, reconnecting or direct/relay changes.
Transport creation, requests and cleanup run off the Android main thread.

## Upgrade and owner acceptance

Build from the same checkout; review hashes from the milestone report. Do not
replace a running agent automatically. The owner may stop their existing foreground
agent, preserve its private state, then run the new binary with the **same** state
directory. Do not run setup/init/configure, replace certificates or re-pair merely
to upgrade. Keep the existing binary for rollback. Telemetry and relay protocol 1
remain compatible with 0.5.1; no relay upgrade is needed. Downgrading the agent leaves
additive actions/journal files unused; no automatic state deletion is appropriate.

Update Android with `adb -s 80d8419d install -r PATH_TO_REVIEWED_APK`; never uninstall
or clear data. The owner can define a harmless local script in a private temporary
directory, enable it, grant only its exact ID to the existing phone client, refresh
actions, add a widget and verify one marker per explicit activation over LAN and
relay. Confirm IDs, telemetry, preferences and existing dashboards remain unchanged.
Actual desktop/application/power actions require separate explicit owner acceptance.
No automatic service installation or production registry changes are part of M3.3.

Activity recreation/backgrounding can replace the authenticated connection generation.
An unsubmitted confirmation is canceled in that case; activate again and confirm on
the fresh session. Encrypted credential reads always use the saved primary profile
association, while requests use the captured verified secondary/relay transport.
Neither operation rewrites trust or changes the saved endpoint.
