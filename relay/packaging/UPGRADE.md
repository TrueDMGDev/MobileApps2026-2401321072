# Manual upgrade of an existing relay to 0.5.1

Owner-run procedure only. Development/testing does not log in to the home server,
deploy binaries or change DNS, NPM, firewall or routing. Keep the existing private
listen address, public origin, TLS/proxy mode, systemd unit, config and registry paths.
The examples below use the original service-template paths; adapt them after review.

1. Build in `relay/` on the development machine for the LXC architecture:

   ```sh
   CGO_ENABLED=0 go build -trimpath -o /tmp/deckline-relay-0.5.1 ./cmd/deckline-relay
   sha256sum /tmp/deckline-relay-0.5.1
   ```

2. Transfer **only the binary** using your existing trusted administration channel.
   Verify its SHA-256 against the development output. Do not transfer registrations
   or application secrets. No new container, public port or DNS entry is needed.

3. In the **target LXC administration terminal**, stop the existing service before
   taking a consistent private backup. These are not SteamOS commands:

   ```sh
   systemctl stop deckline-relay.service
   install -d -m 0700 /var/backups/deckline-relay-before-0.5.1
   cp -a /var/lib/deckline-relay /var/backups/deckline-relay-before-0.5.1/state
   cp -a /usr/local/bin/deckline-relay /var/backups/deckline-relay-before-0.5.1/binary
   ```

   Use a new backup directory if that example already exists. If `registry` or direct
   TLS key paths are outside the state directory, back them up privately too. Keep
   service-account ownership, 0700 state directories and 0600 config/registry files.

4. Replace the executable and start the same service:

   ```sh
   install -m 0755 /tmp/deckline-relay-0.5.1 /usr/local/bin/deckline-relay
   /usr/local/bin/deckline-relay
   systemctl start deckline-relay.service
   systemctl status deckline-relay.service --no-pager
   ```

   Do **not** run `init`, replace config, clear the registry or recreate registrations.
   Existing version-1 config/registry and role credential hashes remain valid. The new
   optional invitation records are added on demand. Creation/redemption/revocation
   use the same registry lock as legacy register/revoke operations; no ongoing service
   restart is needed for invitation changes.

5. From an independent connection verify normal HTTPS `/healthz` and `/readyz` at
   **your existing origin**, without `-k`. Verify NPM still passes WebSocket upgrades,
   supports POST `/relay/v1/invitations/redeem` and has no request-body/auth-header
   logging. Existing proxy routing should already cover this path; do not blindly
   alter it. Health/readiness alone do not prove authenticated WSS or inner telemetry.

6. In the relay host's private operator terminal:

   ```sh
   runuser -u deckline-relay -- /usr/local/bin/deckline-relay invite \
     --config /var/lib/deckline-relay/config.json --name 'Acceptance desktop'
   ```

   Privately copy the invitation to `decklined relay connect` on the computer, then
   start its agent and use the existing-profile secure QR workflow documented in
   [onboarding](../../agent/ONBOARDING.md). No registration-file transfer is needed.

7. Complete the owner-assisted public acceptance checklist: authenticated outbound
   agent WSS, phone on mobile data only with no LAN/VPN/ADB tunnel to the agent,
   new QR reviewed privately, Relay status and actual changing telemetry; return
   to Wi-Fi and verify Automatic/Direct/Relay modes. Test denial/revocation using
   isolated acceptance registrations, never production clients. Preserve the app,
   data and test APK; no uninstall/clear, production key deletion or display-wide
   captures. Compare workspace/preferences/encrypted credential hashes around any
   installation. Never capture QR codes, pairing secrets or personal phone content.

Rollback requires a deliberate owner review: old binaries strictly reject the new
`invitations` field. Do not run old/new writers concurrently or start 0.5.0 against
an updated registry. A pre-upgrade consistent backup restores only the registrations
that existed then; later issued routes would be lost. Prefer fixing forward or
reviewing a rollback plan with a fresh protected backup. Do not edit away security
records or overwrite a live registry to make an older binary start.

Public authenticated WSS and genuine physical mobile-data pairing are acceptance
gates, not claims made by this guide or by loopback integration tests.
