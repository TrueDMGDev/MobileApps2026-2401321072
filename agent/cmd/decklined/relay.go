package main

import (
	"flag"
	"fmt"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/provision"
	"io"
)

func relayCommand(args []string, out, errOut io.Writer) int {
	if len(args) == 0 {
		fmt.Fprintln(errOut, "Usage: relay configure --state-dir DIR --registration-file FILE --destination IP:PORT | relay status --state-dir DIR")
		return 2
	}
	s := provision.Default()
	f := flag.NewFlagSet("relay", flag.ContinueOnError)
	f.SetOutput(errOut)
	f.StringVar(&s.Dir, "state-dir", s.Dir, "private agent state")
	bundle := f.String("registration-file", "", "private operator registration bundle")
	destination := f.String("destination", "", "one of this agent's configured API listeners")
	if f.Parse(args[1:]) != nil || f.NArg() != 0 {
		return 2
	}
	switch args[0] {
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
			fmt.Fprintln(out, "Configured relay:", c.Registration.URL, "route", c.Registration.Route, "destination", c.Destination, "— configuration only; live status is reported by serve.")
		}
		return 0
	default:
		return 2
	}
}
