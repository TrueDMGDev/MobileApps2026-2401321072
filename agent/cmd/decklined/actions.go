package main

import (
	"bufio"
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"strings"

	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/actions"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/controls"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/provision"
)

func actionCommand(args []string, input io.Reader, out, errOut io.Writer) int {
	if len(args) == 0 {
		fmt.Fprintln(out, "actions list|discover|add|show|edit|enable|disable|remove [--state-dir DIR] [--id ID]. Changes apply live. Use COMMAND --help.")
		return 0
	}
	op := args[0]
	s := provision.Default()
	f := flag.NewFlagSet("actions "+op, flag.ContinueOnError)
	f.SetOutput(errOut)
	f.StringVar(&s.Dir, "state-dir", s.Dir, "existing private agent state")
	var d actions.Definition
	f.StringVar(&d.ID, "id", "", "stable action ID; generated on add")
	f.StringVar(&d.Name, "name", "", "public name")
	f.StringVar(&d.Description, "description", "", "public description")
	f.StringVar(&d.Type, "type", "", "command/application/url/shortcut/system")
	f.StringVar(&d.Icon, "icon", "", "icon identifier")
	f.BoolVar(&d.Confirmation, "confirm", false, "require server confirmation")
	f.IntVar(&d.TimeoutSeconds, "timeout", 10, "execution timeout 1..60 seconds")
	f.StringVar(&d.Executable, "exec", "", "absolute local executable")
	f.Func("arg", "literal argument, repeatable", func(v string) error { d.Arguments = append(d.Arguments, v); return nil })
	f.StringVar(&d.DesktopID, "desktop-id", "", "installed ID from discover")
	f.StringVar(&d.URL, "url", "", "locally approved http/https URL")
	f.StringVar(&d.Shortcut, "shortcut", "", "X11 chord; Wayland unsupported")
	f.StringVar(&d.System, "system", "", "lock/suspend/restart/shutdown")
	enabled := f.Bool("enable", false, "enable a new non-power action explicitly")
	clearArgs := f.Bool("clear-args", false, "remove command arguments on edit")
	if e := f.Parse(args[1:]); e != nil {
		if errors.Is(e, flag.ErrHelp) {
			return 0
		}
		return 2
	}
	if f.NArg() != 0 {
		return 2
	}
	fail := func(e error) int { fmt.Fprintln(errOut, e); return 2 }
	if _, e := s.Load(); e != nil {
		return fail(e)
	}
	store := actions.Store{Dir: s.Dir}
	r, e := store.Read()
	if e != nil {
		return fail(e)
	}
	if op == "discover" {
		for _, a := range actions.Applications() {
			fmt.Fprintln(out, a.ID, a.Name)
		}
		return 0
	}
	if op == "list" {
		for _, a := range r.Actions {
			fmt.Fprintf(out, "%s\t%s\t%s\tenabled=%t\t%s\n", a.ID, a.Name, a.Type, a.Enabled, (actions.Linux{}).Availability(context.Background(), a))
		}
		return 0
	}
	var old *actions.Definition
	for _, a := range r.Actions {
		if a.ID == d.ID {
			copy := a
			old = &copy
		}
	}
	switch op {
	case "show":
		if old == nil {
			return fail(errors.New("action not found"))
		}
		_ = json.NewEncoder(out).Encode(old)
		return 0
	case "remove":
		return actionChanged(store.Remove(d.ID), out, errOut)
	case "enable", "disable":
		if old == nil {
			return fail(errors.New("action not found"))
		}
		old.Enabled = op == "enable"
		return actionChanged(store.Put(*old, true), out, errOut)
	case "edit":
		if old == nil {
			return fail(errors.New("action not found"))
		}
		next := *old
		// A type change never inherits another backend's executable or parameters.
		if d.Type != "" && d.Type != old.Type {
			next.Executable, next.DesktopID, next.URL, next.Shortcut, next.System = "", "", "", "", ""
			next.Arguments = nil
		}
		if *clearArgs {
			next.Arguments = nil
		}
		f.Visit(func(v *flag.Flag) {
			switch v.Name {
			case "name":
				next.Name = d.Name
			case "description":
				next.Description = d.Description
			case "icon":
				next.Icon = d.Icon
			case "confirm":
				next.Confirmation = d.Confirmation
			case "timeout":
				next.TimeoutSeconds = d.TimeoutSeconds
			case "exec":
				next.Executable = d.Executable
			case "arg":
				next.Arguments = d.Arguments
			case "url":
				next.URL = d.URL
			case "desktop-id":
				next.DesktopID = d.DesktopID
			case "shortcut":
				next.Shortcut = d.Shortcut
			case "system":
				next.System = d.System
			case "type":
				next.Type = d.Type
			}
		})
		if next.Type == "system" && next.System != "lock" &&
			(old.Type != "system" || old.System != next.System) {
			next.Enabled, next.Confirmation = false, true
		}
		d = next
	case "add":
		if d.ID == "" {
			b := make([]byte, 16)
			if _, e = rand.Read(b); e != nil {
				return fail(e)
			}
			d.ID = hex.EncodeToString(b)
		}
		if d.Type == "" {
			if e = actionPrompt(&d, input, out); e != nil {
				return fail(e)
			}
		}
		d.Enabled = *enabled
		if d.Type == "system" && d.System != "lock" {
			d.Confirmation = true
			if d.Enabled {
				return fail(errors.New("add power actions disabled; review then run actions enable separately"))
			}
		}
	default:
		return fail(errors.New("unknown actions operation"))
	}
	if e = store.Put(d, op == "edit"); e != nil {
		return fail(e)
	}
	fmt.Fprintln(out, "Action saved:", d.ID, "enabled:", d.Enabled, "availability:", (actions.Linux{}).Availability(context.Background(), d))
	fmt.Fprintln(out, "Execution-definition edits clear previous grants. Grant exact action IDs locally.")
	return 0
}
func actionPrompt(d *actions.Definition, input io.Reader, out io.Writer) error {
	reader := bufio.NewReader(io.LimitReader(input, 16384))
	askRaw := func(label string) (string, error) {
		fmt.Fprint(out, label+": ")
		line, e := reader.ReadString('\n')
		if e != nil {
			return "", errors.New("incomplete interactive input; use explicit flags for headless configuration")
		}
		return strings.TrimSuffix(strings.TrimSuffix(line, "\n"), "\r"), nil
	}
	ask := func(label string) (string, error) {
		line, err := askRaw(label)
		return strings.TrimSpace(line), err
	}
	var e error
	if d.Type, e = ask("Type (command/application/url/shortcut/system)"); e != nil {
		return e
	}
	if d.Name, e = ask("Name"); e != nil {
		return e
	}
	switch d.Type {
	case "command":
		d.Executable, e = ask("Absolute executable")
		if e != nil {
			return e
		}
		for i := 0; i < 33; i++ {
			arg, err := askRaw("Literal argument (blank ends; spaces are preserved)")
			if err != nil {
				return err
			}
			if arg == "" {
				break
			}
			d.Arguments = append(d.Arguments, arg)
		}
	case "application":
		d.DesktopID, e = ask("Desktop ID from actions discover")
	case "url":
		d.URL, e = ask("HTTP/HTTPS URL")
	case "shortcut":
		d.Shortcut, e = ask("X11 key chord")
	case "system":
		d.System, e = ask("System action (lock/suspend/restart/shutdown)")
	}
	if e != nil {
		return e
	}
	answer, e := ask("Require confirmation? (yes/no)")
	d.Confirmation = answer == "yes"
	return e
}
func actionChanged(e error, out, errOut io.Writer) int {
	if e != nil {
		fmt.Fprintln(errOut, e)
		return 2
	}
	fmt.Fprintln(out, "Action policy updated live. No agent restart required.")
	return 0
}
func actionPermissions(args []string, out, errOut io.Writer) int {
	op := args[0]
	s := provision.Default()
	f := flag.NewFlagSet("clients "+op, flag.ContinueOnError)
	f.SetOutput(errOut)
	f.StringVar(&s.Dir, "state-dir", s.Dir, "private agent state")
	client := f.String("client", "", "independent ID from clients list")
	id := f.String("action", "", "one exact action ID; no wildcard")
	permission := f.String("permission", "", "media.read/media.control/audio.read/audio.output/audio.stream/audio.input/audio.defaults")
	target := f.String("target", "*", "exact media/audio target ID, or explicit * scope")
	if e := f.Parse(args[1:]); e != nil {
		if errors.Is(e, flag.ErrHelp) {
			return 0
		}
		return 2
	}
	if f.NArg() != 0 {
		return 2
	}
	if _, e := s.Load(); e != nil {
		fmt.Fprintln(errOut, e)
		return 2
	}
	store := actions.Store{Dir: s.Dir}
	if op == "permissions" {
		r, e := store.Read()
		if e != nil {
			fmt.Fprintln(errOut, e)
			return 2
		}
		for c, ids := range r.Grants {
			if *client == "" || c == *client {
				fmt.Fprintln(out, c, strings.Join(ids, ","))
			}
		}
		permissions, e := (controls.Policy{Store: store}).Read()
		if e != nil {
			fmt.Fprintln(errOut, e)
			return 2
		}
		for c, grants := range permissions.Clients {
			if *client == "" || c == *client {
				for _, g := range grants {
					fmt.Fprintln(out, c, g.Permission, g.Target)
				}
			}
		}
		fmt.Fprintln(out, "Other and newly added actions remain unauthorized. Media/audio require separate grants.")
		return 0
	}
	if !actions.IDPattern.MatchString(*client) || op == "grant" && !s.ClientActive(*client) {
		fmt.Fprintln(errOut, "active independent client required; legacy telemetry tokens cannot receive action permission")
		return 2
	}
	if *permission != "" {
		if *id != "" {
			fmt.Fprintln(errOut, "choose --action or --permission")
			return 2
		}
		return actionChanged((controls.Policy{Store: store}).Grant(*client, *permission, *target, op == "grant"), out, errOut)
	}
	return actionChanged(store.Grant(*client, *id, op == "grant"), out, errOut)
}
