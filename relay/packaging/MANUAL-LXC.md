# Manual deployment: Proxmox LXC + Nginx Proxy Manager

These are instructions for the owner, not evidence of deployment. `relay.example.org` is a
replaceable example hostname. For an existing deployment use [UPGRADE.md](UPGRADE.md). No LXC, DNS, router, firewall, NPM or system service changes are automatic.
Start with one vCPU / 512 MiB RAM on an existing supported LXC. Actual capacity must be measured.
The binary is Linux amd64; build for the LXC architecture if different. Root commands below
are for the **target LXC only**, never SteamOS. Review them before executing.

1. From the repository root, build on the development machine using the provided Go installation:

```sh
cd relay
PATH="$HOME/.local/opt/go/bin:$PATH" CGO_ENABLED=0 go build -trimpath \
  -o /tmp/deckline-relay ./cmd/deckline-relay
sha256sum /tmp/deckline-relay
```

2. Privately transfer the binary and `packaging/deckline-relay.service` to your LXC using your
   existing authenticated SSH/SCP route (replace `LXC_HOST` with your actual nonsecret address):

```sh
scp /tmp/deckline-relay LXC_HOST:/tmp/deckline-relay
scp packaging/deckline-relay.service LXC_HOST:/tmp/deckline-relay.service
```

3. In the LXC's own administration terminal (requires your explicit local authorization):

```sh
getent passwd deckline-relay || useradd --system --home-dir /var/lib/deckline-relay --shell /usr/sbin/nologin deckline-relay
install -m 0755 /tmp/deckline-relay /usr/local/bin/deckline-relay
install -d -m 0700 -o deckline-relay -g deckline-relay /var/lib/deckline-relay
runuser -u deckline-relay -- /usr/local/bin/deckline-relay init --config /var/lib/deckline-relay/config.json
```

Verify the transferred SHA-256. Edit the private configuration in that LXC:
`publicUrl` = `https://relay.example.org`, `listen` = the LXC's **specific private IP:8787**
if NPM is on another host (otherwise keep loopback), `mode` = `reverse-proxy`. Do not use
an unprotected broad bind. Permit only NPM's private IP to reach 8787 using your existing
network policy; no guessed firewall command is supplied because the actual topology is unknown.
Keep registry path and private ownership. Review all example limits against your workload.

4. Point your owned DNS hostname at the intended public reverse proxy, configure NPM as
   documented in ../README.md, and obtain a valid HTTPS certificate. Do not forward the desktop
   agent's API port. These are manual DNS/NPM/network operations; do not publish 8787 itself.

5. Run the relay in the LXC foreground first:

```sh
runuser -u deckline-relay -- /usr/local/bin/deckline-relay serve --config /var/lib/deckline-relay/config.json
```

From another internet connection verify `curl --fail https://relay.example.org/healthz` and
`/readyz` without `-k`. Verify public certificate name/chain and WSS upgrades through NPM.
An unauthenticated tunnel request must fail; health alone does not prove WSS works.
After reviewing the service template, stop the foreground process and optionally install it:

```sh
install -m 0644 /tmp/deckline-relay.service /etc/systemd/system/deckline-relay.service
systemctl daemon-reload
systemctl enable --now deckline-relay
systemctl status deckline-relay --no-pager
```

6. Recommended onboarding: issue a short-lived invitation with `deckline-relay invite
--config /var/lib/deckline-relay/config.json --name Desktop` in a private terminal,
then privately copy it to `decklined relay connect` on the agent. See
[onboarding](../../agent/ONBOARDING.md). No registration-file transfer is needed.

Advanced compatibility only: create an isolated agent registration privately:

```sh
runuser -u deckline-relay -- /usr/local/bin/deckline-relay register \
  --config /var/lib/deckline-relay/config.json --name 'Acceptance agent' \
  --out /var/lib/deckline-relay/acceptance-registration.json
```

Transfer that 0600 bundle privately to a 0700 directory on the agent computer with your own
secure administration tools. Never paste its contents here. Follow the agent configuration and
QR instructions in ../README.md. Keep `pair` running while scanning; expired QR codes need a
fresh invocation. A registration is not an application client credential.

7. Genuine remote acceptance requires the owner to switch the Xiaomi to **mobile data only**,
   disable any VPN providing agent reachability, and confirm that no ADB reverse/network tunnel
   connects to the agent. Scan a fresh QR and review identity; verify Relay indicator and actual
   telemetry, then manually return to Wi-Fi and test Automatic/Direct/Relay preferences. Do not
   clear app data or uninstall either APK. Use only application-window screenshots, and never
   capture QR/camera/pairing screens. Restore your network preferences after the test.

No server login details, root passwords, registrar/API tokens or operational credentials need
to be shared with this chat. Public deployment and genuine mobile-data results remain unverified
until performed and observed separately from the loopback fixtures.
