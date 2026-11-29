package main

import (
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/provision"
	"io"
	"strings"
)

func parseFlags(f *flag.FlagSet, args []string) int {
	if e := f.Parse(args); e != nil {
		if errors.Is(e, flag.ErrHelp) {
			return 0
		}
		return 2
	}
	return -1
}
func configCommand(args []string, out, errOut io.Writer) int {
	if len(args) == 0 {
		fmt.Fprintln(errOut, "Usage: config show|validate|get|set [--state-dir DIR] [KEY [VALUE]]\nKeys: name, listen, interface, also-listen (comma-separated). Flags precede keys. Secrets are never displayed.")
		return 2
	}
	s := provision.Default()
	f := flag.NewFlagSet("config "+args[0], flag.ContinueOnError)
	f.SetOutput(errOut)
	f.StringVar(&s.Dir, "state-dir", s.Dir, "private state directory")
	if code := parseFlags(f, args[1:]); code >= 0 {
		return code
	}
	fail := func(e error) int { fmt.Fprintln(errOut, e); return 1 }
	c, e := s.Load()
	if e != nil {
		return fail(e)
	}
	values := map[string]string{"name": c.Name, "listen": c.Listen, "interface": c.Interface, "also-listen": strings.Join(c.AlsoListen, ",")}
	switch args[0] {
	case "show":
		if f.NArg() != 0 {
			return 2
		}
		r, e := s.Relay()
		if e != nil {
			return fail(e)
		}
		view := map[string]any{"settings": c, "relay": "not configured", "credentials": "[redacted]"}
		if r != nil {
			view["relay"] = map[string]any{"origin": r.Registration.URL, "route": r.Registration.Route, "enabled": !r.Disabled, "destination": r.Destination}
		}
		b, _ := json.MarshalIndent(view, "", "  ")
		fmt.Fprintln(out, string(b))
		return 0
	case "validate":
		if f.NArg() != 0 {
			return 2
		}
		if e := s.Validate(); e != nil {
			return fail(e)
		}
		fmt.Fprintln(out, "Configuration, private state, certificate/key and relay destination valid.")
		return 0
	case "get":
		if f.NArg() != 1 {
			return 2
		}
		value, ok := values[f.Arg(0)]
		if !ok {
			fmt.Fprintln(errOut, "unknown or secret key; use config show for redacted configuration")
			return 2
		}
		fmt.Fprintln(out, value)
		return 0
	case "set":
		if f.NArg() != 2 {
			return 2
		}
		switch f.Arg(0) {
		case "name":
			c.Name = f.Arg(1)
		case "listen":
			c.Listen = f.Arg(1)
		case "interface":
			c.Interface = f.Arg(1)
		case "also-listen":
			c.AlsoListen = nil
			if f.Arg(1) != "" {
				c.AlsoListen = strings.Split(f.Arg(1), ",")
			}
		default:
			fmt.Fprintln(errOut, "unknown or secret key")
			return 2
		}
		if e := s.UpdateSettings(c); e != nil {
			return fail(e)
		}
		fmt.Fprintln(out, "Configuration saved atomically; identity, TLS trust and client credentials preserved. Restart serve.")
		return 0
	default:
		return 2
	}
}
