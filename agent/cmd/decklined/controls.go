package main

import (
	"context"
	"encoding/json"
	"flag"
	"fmt"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/controls"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/provision"
	"io"
	"time"
)

func controlsCommand(domain string, args []string, out, errOut io.Writer) int {
	f := flag.NewFlagSet(domain, flag.ContinueOnError)
	f.SetOutput(errOut)
	s := provision.Default()
	f.StringVar(&s.Dir, "state-dir", s.Dir, "private agent state")
	if len(args) == 0 || args[0] != "list" {
		fmt.Fprintln(errOut, "Usage: decklined", domain, "list [--state-dir DIR] (read-only)")
		return 2
	}
	if e := f.Parse(args[1:]); e != nil || f.NArg() != 0 {
		return 2
	}
	if _, e := s.Load(); e != nil {
		fmt.Fprintln(errOut, e)
		return 2
	}
	ctx, cancel := context.WithTimeout(context.Background(), 6*time.Second)
	defer cancel()
	var value any
	var e error
	if domain == "media" {
		p := &controls.MPRIS{}
		defer p.Close()
		value, e = p.Snapshot(ctx)
	} else {
		value, e = controls.NewPulse().Snapshot(ctx)
	}
	if e != nil {
		fmt.Fprintln(errOut, "Provider unavailable. Media needs a session bus and MPRIS player; audio needs /usr/bin/pactl JSON and a local audio server.")
		return 2
	}
	_ = json.NewEncoder(out).Encode(value)
	return 0
}
