# Multimedia and audio (0.7.0)

Decklined is a regular-user agent. Playback uses the graphical session's MPRIS
D-Bus interfaces through godbus/dbus v5.2.4 (pure Go). Audio uses the existing
`/usr/bin/pactl` PulseAudio JSON interface, including PipeWire's PulseAudio server.
SteamOS KDE discovery confirmed a session bus, pactl JSON and PipeWire object
serials. Fedora KDE is a target, not a verified installation. No service/package
installation or audio-server configuration is performed.

`wpctl` provides useful WirePlumber diagnostics but its human output and graph
IDs are not used as a remote contract. The selected audio implementation needs
JSON info/sinks/sources/sink-inputs, an audio-server cookie and stream object.serial;
streams lacking a safe identity are omitted. Missing providers are unavailable.

## Local setup and permissions

Use the same private agent state, identity and certificate when upgrading. Stop
and replace your binary yourself, then run `decklined serve` normally. No re-pairing,
relay upgrade or additional ports are required. Do not copy or regenerate state.
Read-only diagnostics (their output contains private track/application metadata):

```sh
decklined media list --state-dir /path/to/private/state
decklined audio list --state-dir /path/to/private/state
decklined doctor --offline --state-dir /path/to/private/state
decklined clients list --state-dir /path/to/private/state
decklined clients permissions --client CLIENT_ID --state-dir /path/to/private/state
```

Existing and newly enrolled clients receive **no media/audio permissions**. The
local Linux operator explicitly grants a paired independent client. A legacy
shared telemetry token, relay invitation or relay registration cannot receive these
grants. The running agent reads policy changes; no remote grant endpoint exists.

| Permission | Access |
|---|---|
| `media.read` | Player/track metadata and approved artwork |
| `media.control` | Fixed supported playback, seek, shuffle, repeat and player-volume operations |
| `audio.read` | Audio device/stream names, levels and mute/default state |
| `audio.output` | Output volume and explicit mute/unmute |
| `audio.stream` | Playback stream volume and explicit mute/unmute |
| `audio.input` | Input volume and explicit microphone mute/unmute; never audio capture |
| `audio.defaults` | Default input/output selection |

Each grant has an exact discovered target ID or an explicit `'*'` scope. Read and
control grants are independent; control requires corresponding read permission.
For example, in a private terminal, after reviewing the client's identity:

```sh
decklined clients grant --client CLIENT_ID --permission media.read --target '*' --state-dir /path/to/private/state
decklined clients grant --client CLIENT_ID --permission media.control --target PLAYER_ID --state-dir /path/to/private/state
decklined clients revoke-permission --client CLIENT_ID --permission media.control --target PLAYER_ID --state-dir /path/to/private/state
```

Audio grants use the same syntax. Grant only required permissions/targets. A wildcard
control grant includes future targets; a stream-specific grant must be re-established
when that runtime stream is replaced. Existing per-action grants remain separate.
`clients revoke CLIENT_ID` invalidates its authentication and cleans both grant stores.
Revocation is checked before each command and again immediately before invocation;
an operation already handed to the desktop cannot be undone. Displayed permissions
update on the next bounded refresh.

## Android widgets

Select a connected computer and dashboard, Add widget → Media → subtype, then
choose a player or audio target. Save label, icon, accent and compact/full-width
size. Offline editing is supported; discovery needs an authorized current connection.
Now Playing includes metadata, optional artwork, progress and supported controls.
Playback controls, Volume slider, Mute button, Microphone, Output device selector
and Input device selector provide smaller independent configurations. Dashboard
mixes metrics/actions/media; Deck shows action and media widgets from the same board.
The complete three-choice creation redesign is a later milestone.

Automatic player selection retains a currently playing selection, otherwise chooses
the first sorted playing player, retains an existing idle selection, then falls back
to the first sorted player. Explicit bindings never redirect to another player.
The stable player ID derives from its well-known MPRIS bus name; an instance ID
includes the bus epoch and unique owner. Seek carries the current opaque track ID.
Instance/track mismatches reject delayed commands. Applications that change their
well-known bus name cannot be safely matched automatically.

Devices use hashed kind + native name, independent of numeric enumeration. A saved
application stream is a runtime binding: its ID includes a provider boot epoch,
server cookie, object serial and numeric index. A restarted stream/agent/server is
unavailable until explicitly selected again, rather than controlling a reused index.
Logical default output/input bindings deliberately follow the observed default.
Fresh backend identity checks reduce index-reuse races; the pactl protocol cannot
make checking an object and setting its numeric stream ID atomic. A same-session
replacement in that narrow interval remains a backend limitation.

Volume is normalized 0–100 percent. Discovery reports the highest channel level;
a single target volume command sets that target’s channels to the same percentage
(and can reset its channel balance). Per-channel/balance editing is not implemented. Existing amplification is displayed clamped to
100 with an API `amplified` flag; commands above 100 are rejected. Changing volume
never invokes mute/unmute. Microphone unmute is a separate explicit button. Dragging
emits its final absolute value on release; keyboard/accessibility changes are user
operations, while programmatic slider binding sends nothing. Interrupted operations
are not queued or retried after reconnecting. `accepted` confirms backend invocation,
not its effect: subsequent state is authoritative.

Default-device commands change only the default. Deckline never issues stream-move
commands; desktop session policy may move existing streams. Existing stream movement
is not guaranteed. Recording streams, audio capture/streaming and graph editing are
not implemented.

## Updates and limits

The foreground authenticated connection controls repository lifetime. Android reads
media/audio state every two seconds, with one in-flight refresh and one activation.
Agent snapshots are shared across clients for two seconds; MPRIS property/owner
signals coalesce into a single invalidation bit (no signal queue) and invalidate
the media cache with a one-second minimum interval. Position
still refreshes by polling; no signal flood becomes a network queue. Audio uses at
most four bounded helpers per uncached snapshot, not one helper per widget. Commands
refresh targets independently. No media history is persisted.

Limits: 8 players; 16 outputs, 16 inputs, 32 playback streams; 64 targets; 64 KiB
JSON replies; 1 KiB requests; fixed helper path/arguments, 1 MiB helper output and
1.5-second deadline per invocation; 6-second command budget. Four global commands,
one per client, 60/client/minute and 240/global/minute. Durable deduplication keeps
256 client+UUID receipts for ten minutes. The existing API also limits concurrent
requests/telemetry subscribers. Cache reads and controls from a slow client cannot
create an unbounded provider or network queue.

## Artwork and threat boundary

Only PNG/JPEG regular files under the current user's cache directory are accepted:
resolved paths must remain under that root; final symlinks/special files are rejected.
No HTTP(S) artwork fetch, arbitrary URL proxy or path endpoint exists. Limits are
512 KiB/source, 1024×1024 decoded dimensions, 8 entries/one-minute TTL on the agent,
8 MiB bitmap LRU and two simultaneous downloads on Android. Cached validated images
avoid repeated decoding; file reads remain local. The API exposes an opaque content
hash, never a local path. Authentication and current target read permission are
required for each image. Artwork omission never disables controls. OS-level stalls
on an unusual mounted cache filesystem cannot be given a strict deadline by regular
file I/O; use a local cache filesystem.

The session bus/audio server and same-user files are local trust boundaries. A
compromised locally authorized player may lie about state. A compromised phone can
read metadata and change only its granted targets/capabilities, including unmuting a
microphone if input control was explicitly granted. It cannot capture microphone
audio or grant itself permissions. Inner TLS, certificate/SAN pinning, agent identity,
independent bearer credentials and existing relay admission remain mandatory.

Native MPRIS fixture tests use a private D-Bus and observed mock player properties.
Audio command tests inject a recording helper runner. Production direct/relay
integration tests check actual mutable fixture state. None of these prove actual
owner desktop playback/audio behavior or public multimedia acceptance.

## Owner-assisted acceptance

After reviewing the upgrade, use a player that is already running; do not start
applications merely for a test. Review read-only discovery privately, grant only the
chosen client/targets and note original volume/mute/defaults. For each operation,
perform it yourself or authorize it individually: pause/play, next/previous, output
volume, selected application volume, microphone mute/unmute and default switching
only when another device exists. Verify the observed desktop state and restore it
where appropriate. Change state on the desktop and check Android updates within a
few seconds. Repeat chosen operations over direct LAN and then public relay/mobile
data. Report unavailable players/devices instead of manufacturing a pass.
