// decklined is a regular-user, explicitly provisioned HTTPS/WSS telemetry service.
package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"io"
	"os"
	"os/signal"
	"syscall"
	"time"

	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/api"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/config"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/provision"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/telemetry"
)

const version = "0.3.0"

func main() { os.Exit(run(os.Args[1:], os.Stdout, os.Stderr)) }
func run(args []string, stdout, stderr io.Writer) int {
	if len(args) > 0 {
		switch args[0] {
		case "init", "serve", "fingerprint", "rotate-token", "revoke-token":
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
		fmt.Fprintln(f.Output(), "Usage: decklined [--help | --version | --check-config [--name NAME] [--listen IP:PORT]]\nCommands: init, serve, fingerprint, rotate-token, revoke-token\nRead-only telemetry over authenticated HTTPS/WSS; no actions or media controls.")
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
	f := flag.NewFlagSet(name, flag.ContinueOnError)
	f.SetOutput(stderr)
	f.StringVar(&dir, "state-dir", dir, "private agent state directory")
	if name == "init" {
		f.StringVar(&cfg.Name, "name", cfg.Name, "agent display name")
		f.StringVar(&cfg.ListenAddress, "listen", cfg.ListenAddress, "explicit numeric IP:port (default loopback)")
		f.StringVar(&iface, "interface", "", "optional single interface for network rates")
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
	switch name {
	case "init":
		if e := cfg.Validate(); e != nil {
			return fail(e)
		}
		token, e := store.Initialize(provision.Settings{Name: cfg.Name, Listen: cfg.ListenAddress, Interface: iface})
		if e != nil {
			return fail(e)
		}
		finger, e := store.Fingerprint()
		if e != nil {
			return fail(e)
		}
		fmt.Fprintln(stdout, "Certificate SHA-256:", finger)
		fmt.Fprintln(stdout, "Pairing token (shown only by explicit provisioning; do not record or share logs):")
		fmt.Fprintln(stdout, token)
		return 0
	case "fingerprint":
		finger, e := store.Fingerprint()
		if e != nil {
			return fail(e)
		}
		fmt.Fprintln(stdout, "Certificate SHA-256:", finger)
		return 0
	case "rotate-token":
		token, e := store.Rotate()
		if e != nil {
			return fail(e)
		}
		fmt.Fprintln(stdout, "Previous credential revoked. New pairing token:")
		fmt.Fprintln(stdout, token)
		return 0
	case "revoke-token":
		if e := store.Revoke(); e != nil {
			return fail(e)
		}
		fmt.Fprintln(stdout, "Credential revoked. Rotate locally before pairing again.")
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
		info := api.Info{ID: settings.ID, Name: settings.Name, Version: version, APIVersion: 1, OS: "linux", CPUModel: provider.CPUModel(), Capabilities: []string{"telemetry", "telemetry.stream"}, GPUs: sample.GPUs, NetworkInterface: sample.NetworkInterface}
		server := api.New(ctx, store, hub, info)
		finger, _ := store.Fingerprint()
		fmt.Fprintln(stdout, "decklined", version, "HTTPS/WSS", settings.Listen)
		fmt.Fprintln(stdout, "Certificate SHA-256:", finger)
		fmt.Fprintln(stdout, "Regular-user read-only telemetry. No credentials are logged.")
		if e = server.Serve(ctx, settings.Listen, cert, key); e != nil {
			return fail(e)
		}
		return 0
	}
	return 2
}
