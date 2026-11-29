package main

import (
	"flag"
	"fmt"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/provision"
	"io"
	"os"
)

func relayCommand(args []string, out, errOut io.Writer) int {
	if len(args) == 0 {
		fmt.Fprintln(errOut, "Usage: relay connect|disconnect|reconnect|status|configure [--state-dir DIR]. Use COMMAND --help. Changes require serve restart.")
		return 2
	}
	if args[0] == "connect" {
		return connectRelay(args[1:], os.Stdin, out, errOut, nil)
	}
	s := provision.Default()
	f := flag.NewFlagSet("relay", flag.ContinueOnError)
	f.SetOutput(errOut)
	f.StringVar(&s.Dir, "state-dir", s.Dir, "private agent state")
	bundle := f.String("registration-file", "", "private operator registration bundle")
	destination := f.String("destination", "", "one of this agent's configured API listeners")
	forget := f.Bool("forget", false, "disconnect: permanently remove local relay credentials and pending recovery; operator registration is NOT revoked")
	if code := parseFlags(f, args[1:]); code >= 0 {
		return code
	}
	if f.NArg() != 0 || (*forget && args[0] != "disconnect") {
		return 2
	}
	switch args[0] {
	case "disconnect", "reconnect":
		if e := s.SetRelayEnabled(args[0] == "reconnect", *forget); e != nil {
			fmt.Fprintln(errOut, e)
			return 1
		}
		fmt.Fprintln(out, "Relay configuration updated. Restart serve. Direct connectivity and agent identity preserved.")
		if *forget {
			fmt.Fprintln(out, "Local credentials removed; ask the operator to revoke the old route separately.")
		}
		return 0
	case "configure":
		if e := s.ConfigureRelay(*bundle, *destination); e != nil {
			fmt.Fprintln(errOut, e)
			return 2
		}
		fmt.Fprintln(out, "Relay configured. Identity, application credentials and listeners preserved. Start serve to connect.")
		return 0
	case "status":
		c, e := s.Relay()
		if e != nil {
			fmt.Fprintln(errOut, e)
			return 2
		}
		if c == nil {
			fmt.Fprintln(out, "Relay not configured.")
		} else {
			fmt.Fprintln(out, "Configured relay:", c.Registration.URL, "route", c.Registration.Route, "destination", c.Destination, "enabled", !c.Disabled)
		}
		printLiveStatus(s, out)
		return 0
	default:
		return 2
	}
}
