// decklined currently provides help, version and local configuration validation only.
package main

import (
	"errors"
	"flag"
	"fmt"
	"io"
	"os"

	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/config"
)

const version = "0.1.0"

func main() {
	os.Exit(run(os.Args[1:], os.Stdout, os.Stderr))
}

func run(args []string, stdout, stderr io.Writer) int {
	cfg := config.Default()
	flags := flag.NewFlagSet("decklined", flag.ContinueOnError)
	flags.SetOutput(stderr)
	showVersion := flags.Bool("version", false, "print version and exit")
	checkConfig := flags.Bool("check-config", false, "validate options and exit without starting a listener")
	flags.StringVar(&cfg.Name, "name", cfg.Name, "local agent display name (1–64 characters)")
	flags.StringVar(&cfg.ListenAddress, "listen", cfg.ListenAddress, "numeric IP:port to validate; no listener is started")
	flags.Usage = func() {
		fmt.Fprintln(flags.Output(), "Usage: decklined [--help | --version | --check-config [--name NAME] [--listen IP:PORT]]")
		fmt.Fprintln(flags.Output(), "Foundation build: no network service, telemetry, actions or media controls.")
		flags.PrintDefaults()
	}
	if len(args) == 0 {
		flags.SetOutput(stdout)
		flags.Usage()
		return 0
	}
	if err := flags.Parse(args); err != nil {
		if errors.Is(err, flag.ErrHelp) {
			return 0
		}
		return 2
	}
	if flags.NArg() != 0 {
		fmt.Fprintln(stderr, "unexpected positional arguments")
		return 2
	}
	hasOptions := false
	flags.Visit(func(option *flag.Flag) {
		if option.Name == "name" || option.Name == "listen" {
			hasOptions = true
		}
	})
	if *showVersion && (*checkConfig || hasOptions) {
		fmt.Fprintln(stderr, "--version cannot be combined with configuration options")
		return 2
	}
	if *showVersion {
		fmt.Fprintf(stdout, "decklined %s\n", version)
		return 0
	}
	if !*checkConfig {
		fmt.Fprintln(stderr, "use --check-config to validate options; this build cannot start a service")
		return 2
	}
	if err := cfg.Validate(); err != nil {
		fmt.Fprintf(stderr, "invalid configuration: %s\n", err)
		return 2
	}
	fmt.Fprintln(stdout, "Configuration valid. No listener started.")
	return 0
}
