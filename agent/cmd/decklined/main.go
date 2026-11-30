// decklined is a regular-user, explicitly provisioned HTTPS/WSS telemetry service.
package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/localcontrol"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/connector"
	qr "github.com/piglig/go-qr/v2"
	"io"
	"os"
	"os/signal"
	"strings"
	"sync/atomic"
	"syscall"
	"time"

	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/actions"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/api"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/config"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/controls"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/provision"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/telemetry"
)

const version = "0.7.0"

func main() { os.Exit(run(os.Args[1:], os.Stdout, os.Stderr)) }
func run(args []string, stdout, stderr io.Writer) int {
	if len(args) > 0 {
		switch args[0] {
		case "setup":
			return setupCommand(args[1:], os.Stdin, stdout, stderr)
		case "config":
			return configCommand(args[1:], stdout, stderr)
		case "doctor":
			return doctorCommand(args[1:], stdout, stderr)
		case "relay":
			return relayCommand(args[1:], stdout, stderr)
		case "media", "audio":
			return controlsCommand(args[0], args[1:], stdout, stderr)
		case "actions":
			return actionCommand(args[1:], os.Stdin, stdout, stderr)
		case "clients":
			return clients(args[1:], stdout, stderr)
		case "configure", "pair", "init", "serve", "fingerprint", "rotate-token", "revoke-token":
			return command(args[0], args[1:], stdout, stderr)
		}
	}
	cfg := config.Default()
	f := flag.NewFlagSet("decklined", flag.ContinueOnError)
	f.SetOutput(stderr)
	v := f.Bool("version", false, "print version")
	check := f.Bool("check-config", false, "validate options without starting a listener")
	f.StringVar(&cfg.Name, "name", cfg.Name, "agent display name")
	f.StringVar(&cfg.ListenAddress, "listen", cfg.ListenAddress, "specific numeric IP:port; never wildcard")
	f.Usage = func() {
		fmt.Fprintln(f.Output(), "Usage: decklined [--help | --version | --check-config [--name NAME] [--listen IP:PORT]]\nCommands: setup, config show/get/set/validate, doctor, relay connect/disconnect/reconnect/status/configure, init, configure, serve, pair, clients list/revoke/permissions/grant/revoke-permission, actions list/discover/add/show/edit/enable/disable/remove, media list, audio list, fingerprint, rotate-token, revoke-token\nAuthenticated telemetry, actions, media and audio with explicit local client grants.")
		f.PrintDefaults()
	}
	if len(args) == 0 {
		f.SetOutput(stdout)
		f.Usage()
		return 0
	}
	if e := f.Parse(args); e != nil {
		if errors.Is(e, flag.ErrHelp) {
			return 0
		}
		return 2
	}
	if f.NArg() != 0 {
		fmt.Fprintln(stderr, "unexpected positional arguments")
		return 2
	}
	options := false
	f.Visit(func(v *flag.Flag) {
		if v.Name == "name" || v.Name == "listen" {
			options = true
		}
	})
	if *v && (*check || options) {
		fmt.Fprintln(stderr, "--version cannot be combined with configuration options")
		return 2
	}
	if *v {
		fmt.Fprintln(stdout, "decklined "+version)
		return 0
	}
	if !*check {
		fmt.Fprintln(stderr, "use --check-config to validate options, or provision locally and use serve")
		return 2
	}
	if e := cfg.Validate(); e != nil {
		fmt.Fprintln(stderr, "invalid configuration:", e)
		return 2
	}
	fmt.Fprintln(stdout, "Configuration valid. No listener started.")
	return 0
}
func command(name string, args []string, stdout, stderr io.Writer) int {
	store := provision.Default()
	cfg := config.Default()
	dir := store.Dir
	iface := ""
	var additional []string
	endpoint := ""
	directOnly := false
	showLegacy := false
	f := flag.NewFlagSet(name, flag.ContinueOnError)
	f.SetOutput(stderr)
	f.StringVar(&dir, "state-dir", dir, "private agent state directory")
	if name == "init" || name == "rotate-token" {
		f.BoolVar(&showLegacy, "show-legacy-token", false, "explicitly display a new legacy token in a private terminal; prefer QR pairing")
	}
	if name == "pair" {
		f.BoolVar(&directOnly, "direct-only", false, "emit the original direct-only QR")
		f.StringVar(&endpoint, "endpoint", "", "optional https://IP:port override; defaults to the configured primary listener")
	}
	if name == "init" || name == "configure" {
		f.StringVar(&cfg.Name, "name", cfg.Name, "agent display name")
		f.StringVar(&cfg.ListenAddress, "listen", cfg.ListenAddress, "explicit numeric IP:port (default loopback)")
		f.StringVar(&iface, "interface", "", "optional single interface for network rates")
		f.Func("also-listen", "additional explicit concrete IP:port (repeatable, at most three)", func(v string) error { additional = append(additional, v); return nil })
	}
	if e := f.Parse(args); e != nil {
		if errors.Is(e, flag.ErrHelp) {
			return 0
		}
		return 2
	}
	if f.NArg() != 0 {
		fmt.Fprintln(stderr, "unexpected positional arguments")
		return 2
	}
	store.Dir = dir
	fail := func(e error) int { fmt.Fprintln(stderr, e); return 2 }
	if showLegacy {
		terminal, ok := stdout.(*os.File)
		if !ok || !isTerminalInput(terminal) {
			return fail(errors.New("legacy secrets require a private interactive terminal; output cannot be redirected"))
		}
	}
	switch name {
	case "configure":
		if e := store.Reconfigure(provision.Settings{Name: cfg.Name, Listen: cfg.ListenAddress, Interface: iface, AlsoListen: additional}); e != nil {
			return fail(e)
		}
		fmt.Fprintln(stdout, "Endpoint and certificate replaced; agent identity and client hashes retained. Restart serve, then explicitly re-pair Android trust.")
		return 0
	case "pair":
		return pair(store, endpoint, directOnly, stdout, stderr)
	case "init":
		if e := cfg.Validate(); e != nil {
			return fail(e)
		}
		token, e := store.Initialize(provision.Settings{Name: cfg.Name, Listen: cfg.ListenAddress, Interface: iface, AlsoListen: additional})
		if e != nil {
			return fail(e)
		}
		finger, e := store.Fingerprint()
		if e != nil {
			return fail(e)
		}
		fmt.Fprintln(stdout, "Certificate SHA-256:", finger)
		if showLegacy {
			fmt.Fprintln(stdout, "Legacy shared token (private; do not record):")
			fmt.Fprintln(stdout, token)
		} else {
			if e := store.Revoke(); e != nil {
				return fail(e)
			}
			fmt.Fprintln(stdout, "Legacy access disabled; credentials redacted. Start serve and use pair for independent client enrollment.")
		}
		return 0
	case "fingerprint":
		finger, e := store.Fingerprint()
		if e != nil {
			return fail(e)
		}
		fmt.Fprintln(stdout, "Certificate SHA-256:", finger)
		return 0
	case "rotate-token":
		if !showLegacy {
			return fail(errors.New("use --show-legacy-token in a private terminal to authorize rotation and display the new legacy credential"))
		}
		token, e := store.Rotate()
		if e != nil {
			return fail(e)
		}
		fmt.Fprintln(stdout, "Previous legacy shared credential revoked. New legacy token:")
		fmt.Fprintln(stdout, token)
		return 0
	case "revoke-token":
		if e := store.Revoke(); e != nil {
			return fail(e)
		}
		fmt.Fprintln(stdout, "Legacy shared credential revoked. Independent clients remain valid; rotate locally only if legacy access is needed.")
		return 0
	case "serve":
		settings, e := store.Load()
		if e != nil {
			return fail(e)
		}
		cert, key, e := store.TLSFiles()
		if e != nil {
			return fail(e)
		}
		ctx, cancel := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
		defer cancel()
		provider := &telemetry.Linux{Interface: settings.Interface}
		sample := provider.Sample(ctx, time.Now())
		hub := telemetry.NewHub(sample)
		go hub.Collect(ctx, provider)
		info := api.Info{ID: settings.ID, Name: settings.Name, Version: version, APIVersion: 1, OS: "linux", CPUModel: provider.CPUModel(), Capabilities: []string{"telemetry", "telemetry.stream", "actions.v1", "media.v1", "audio.v1"}, GPUs: sample.GPUs, NetworkInterface: sample.NetworkInterface}
		server := api.New(ctx, store, hub, info)
		var relayState atomic.Value
		relayState.Store("not configured")
		stopControl, e := localcontrol.StartWithStatus(ctx, store, func() string { return relayState.Load().(string) })
		if e != nil {
			return fail(e)
		}
		defer stopControl()
		manager, err := actions.New(ctx, actions.Store{Dir: store.Dir}, actions.Linux{}, store.ClientActive)
		if err != nil {
			return fail(err)
		}
		defer manager.Close()
		server.Actions = manager
		controlService, err := controls.New(actions.Store{Dir: store.Dir}, &controls.MPRIS{}, controls.NewPulse(), store.ClientActive)
		if err != nil {
			return fail(err)
		}
		defer controlService.Close()
		server.Controls = controlService
		finger, _ := store.Fingerprint()
		fmt.Fprintln(stdout, "decklined", version, "HTTPS/WSS", settings.Listen)
		fmt.Fprintln(stdout, "Certificate SHA-256:", finger)
		fmt.Fprintln(stdout, "Regular-user telemetry and locally authorized actions. No credentials are logged.")
		groupCtx, stopAll := context.WithCancel(ctx)
		defer stopAll()
		server.Context = groupCtx
		relay, relayErr := store.Relay()
		if relayErr != nil {
			return fail(relayErr)
		}
		listening := make(chan string, len(settings.Addresses()))
		server.OnListening = func(address string) { listening <- address }
		results := make(chan error, len(settings.Addresses()))
		for _, address := range settings.Addresses() {
			go func() { results <- server.Serve(groupCtx, address, cert, key) }()
		}
		remaining := len(settings.Addresses())
		for ready := 0; ready < len(settings.Addresses()); ready++ {
			select {
			case <-listening:
			case e = <-results:
				remaining--
				stopAll()
				for range remaining {
					<-results
				}
				if e != nil {
					return fail(e)
				}
				return 0
			}
		}
		relayDone := make(chan struct{})
		if relay != nil && !relay.Disabled {
			go func() {
				defer close(relayDone)
				_ = (connector.Connector{Registration: relay.Registration, Destination: relay.Destination, Allowed: settings.Addresses(), Status: func(state string) { relayState.Store(state); fmt.Fprintln(stdout, "Relay:", state) }}).Run(groupCtx)
			}()
		} else {
			if relay != nil {
				relayState.Store("disabled")
			}
			close(relayDone)
		}
		defer func() { stopAll(); <-relayDone }()
		e = <-results
		stopAll()
		for range len(settings.Addresses()) - 1 {
			next := <-results
			if e == nil {
				e = next
			}
		}
		if e != nil {
			return fail(e)
		}
		return 0
	}
	return 2
}

func clients(args []string, stdout, stderr io.Writer) int {
	if len(args) > 0 && (args[0] == "permissions" || args[0] == "grant" || args[0] == "revoke-permission") {
		return actionPermissions(args, stdout, stderr)
	}
	if len(args) < 1 {
		fmt.Fprintln(stderr, "Usage: clients list | revoke CLIENT_ID | permissions | grant | revoke-permission [--state-dir DIR]; permission commands use --client ID with --action ID or --permission PERM --target ID|*")
		return 2
	}
	op := args[0]
	args = args[1:]
	id := ""
	if op == "revoke" {
		if len(args) == 0 {
			return 2
		}
		id = args[0]
		args = args[1:]
	}
	store := provision.Default()
	f := flag.NewFlagSet("clients", flag.ContinueOnError)
	f.SetOutput(stderr)
	f.StringVar(&store.Dir, "state-dir", store.Dir, "private agent state directory")
	if f.Parse(args) != nil || f.NArg() != 0 {
		return 2
	}
	if _, e := store.Load(); e != nil {
		fmt.Fprintln(stderr, e)
		return 2
	}
	switch op {
	case "list":
		items, e := store.Clients()
		if e != nil {
			fmt.Fprintln(stderr, e)
			return 2
		}
		fmt.Fprintln(stdout, "Independent clients (legacy shared access is managed separately with revoke-token):")
		for _, c := range items {
			fmt.Fprintf(stdout, "%s  %s  %s\n", c.ID, c.Name, time.UnixMilli(c.EnrolledAt).UTC().Format(time.RFC3339))
		}
		return 0
	case "revoke":
		if e := store.RevokeClient(id); e != nil {
			fmt.Fprintln(stderr, e)
			return 2
		}
		if err := (actions.Store{Dir: store.Dir}).Change(func(r *actions.Registry) error { delete(r.Grants, id); return nil }); err != nil {
			fmt.Fprintln(stderr, "Client revoked; stale action permission metadata could not be cleaned. Access remains revoked.")
		}
		if err := (controls.Policy{Store: actions.Store{Dir: store.Dir}}).Forget(id); err != nil {
			fmt.Fprintln(stderr, "Client revoked; stale media/audio permission metadata could not be cleaned. Access remains revoked.")
		}
		fmt.Fprintln(stdout, "Client revoked; its streams and managed actions stop within about one second.")
		return 0
	default:
		fmt.Fprintln(stderr, "unknown clients operation")
		return 2
	}
}
func pair(store provision.Store, endpoint string, directOnly bool, stdout, stderr io.Writer) int {
	// A redirected QR could leak a live enrollment secret into a log or artifact.
	terminal, ok := stdout.(*os.File)
	if !ok {
		fmt.Fprintln(stderr, "pair requires an interactive private terminal; QR output cannot be redirected")
		return 2
	}
	st, e := terminal.Stat()
	if e != nil || st.Mode()&os.ModeCharDevice == 0 {
		fmt.Fprintln(stderr, "pair requires an interactive private terminal")
		return 2
	}
	// Resolve on the CLI as well as in the server so an updated CLI can pair
	// through an already-running 0.5.1 local-control server without restarting it.
	if endpoint == "" {
		settings, err := store.Load()
		if err != nil {
			fmt.Fprintln(stderr, err)
			return 2
		}
		endpoint = "https://" + settings.Listen + "/"
	}
	var p provision.Pairing
	if e = localcontrol.Request(context.Background(), store, "/pair", map[string]any{"endpoint": endpoint, "directOnly": directOnly}, &p); e != nil {
		fmt.Fprintln(stderr, e)
		return 2
	}
	defer localcontrol.Request(context.Background(), store, "/cancel", map[string]string{"sessionId": p.SessionID}, nil)
	text, e := provision.EncodePairing(p)
	if e != nil {
		fmt.Fprintln(stderr, "QR payload too large; session canceled")
		return 2
	}
	code, e := qr.Encode(text)
	if e != nil {
		fmt.Fprintln(stderr, "QR generation failed; session canceled")
		return 2
	}
	fmt.Fprintln(stdout, "Private single-use enrollment. Anyone with this QR can enroll. Do not record or share it.")
	fmt.Fprintln(stdout, "Expires:", time.UnixMilli(p.ExpiresAt).UTC().Format(time.RFC3339), "— Ctrl+C cancels. Use a terminal at least", code.Size()+8, "columns wide.")
	for _, line := range strings.Split(strings.TrimSuffix(code.String(), "\n"), "\n") {
		fmt.Fprintln(stdout, "\x1b[30;47m"+line+"\x1b[0m")
	}
	ctx, cancel := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer cancel()
	timer := time.NewTimer(time.Until(time.UnixMilli(p.ExpiresAt)))
	defer timer.Stop()
	select {
	case <-ctx.Done():
	case <-timer.C:
	}
	fmt.Fprint(stdout, "\x1b[2J\x1b[HEnrollment expired or canceled. Generate a new QR for another client.\n")
	return 0
}
