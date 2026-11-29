package main

import (
	"flag"
	"fmt"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/provision"
	"io"
	"net"
	"os"
	"strconv"
)

func setupCommand(args []string, in io.Reader, out, errOut io.Writer) int {
	s := provision.Default()
	hostname, _ := os.Hostname()
	if hostname == "" {
		hostname = "Deckline"
	}
	c := provision.Settings{Name: hostname, Listen: "127.0.0.1:8765"}
	f := flag.NewFlagSet("setup", flag.ContinueOnError)
	f.SetOutput(errOut)
	f.StringVar(&s.Dir, "state-dir", s.Dir, "private state directory")
	f.StringVar(&c.Name, "name", c.Name, "computer name (hostname by default)")
	f.StringVar(&c.Listen, "listen", c.Listen, "specific local IP:port; default loopback")
	f.StringVar(&c.Interface, "interface", "", "network interface for rates")
	headless := f.Bool("non-interactive", false, "use explicit flags, without prompts")
	mode := f.String("mode", "local", "local or remote")
	invitation := f.String("invitation-file", "", "private invitation file or - for stdin")
	accepted := f.String("accept-relay", "", "exact HTTPS origin explicitly authorized for remote setup")
	if code := parseFlags(f, args); code >= 0 {
		return code
	}
	if f.NArg() != 0 || (*mode != "local" && *mode != "remote") {
		return 2
	}
	if *headless && *mode == "remote" && (*invitation == "" || *accepted == "") {
		fmt.Fprintln(errOut, "non-interactive remote setup requires --invitation-file FILE (or -) and --accept-relay ORIGIN")
		return 2
	}
	fail := func(e error) int { fmt.Fprintln(errOut, e); return 1 }
	exists := false
	if _, e := os.Lstat(s.Dir); e == nil {
		old, e := s.Load()
		if e != nil {
			return fail(e)
		}
		c = old
		exists = true
		explicitMode := false
		f.Visit(func(v *flag.Flag) {
			if v.Name == "mode" {
				explicitMode = true
			}
		})
		if !explicitMode {
			*mode = "preserve"
		}
		fmt.Fprintln(out, "Existing installation detected. Identity, certificate, paired clients and relay configuration will be preserved. Use config set for settings changes.")
	} else if !os.IsNotExist(e) {
		return fail(e)
	}
	promptIn := newPromptInput(in)
	reader := promptIn.Reader
	prompt := func(label, def string) (string, error) {
		fmt.Fprintf(out, "%s [%s]: ", label, def)
		v, e := readLine(reader)
		if v == "" {
			v = def
		}
		return v, e
	}
	if !*headless {
		if !exists {
			var e error
			c.Name, e = prompt("Computer name", c.Name)
			if e != nil {
				return fail(e)
			}
			interfaces, e := net.Interfaces()
			if e != nil {
				return fail(e)
			}
			choices := []provision.Settings{{Listen: "127.0.0.1:8765"}}
			fmt.Fprintln(out, "0: loopback only (LAN phones cannot connect directly)")
			for _, iface := range interfaces {
				if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 {
					continue
				}
				addresses, _ := iface.Addrs()
				for _, address := range addresses {
					ip, _, e := net.ParseCIDR(address.String())
					if e != nil || !ip.IsGlobalUnicast() {
						continue
					}
					choices = append(choices, provision.Settings{Listen: net.JoinHostPort(ip.String(), "8765"), Interface: iface.Name})
					fmt.Fprintf(out, "%d: %s %s\n", len(choices)-1, iface.Name, ip)
				}
			}
			choice, e := prompt("Listen interface/address number", "0")
			if e != nil {
				return fail(e)
			}
			n, e := strconv.Atoi(choice)
			if e != nil || n < 0 || n >= len(choices) {
				fmt.Fprintln(errOut, "invalid interface choice")
				return 2
			}
			c.Listen = choices[n].Listen
			c.Interface = choices[n].Interface
			c.Listen, e = prompt("Listen IP:port (specific address)", c.Listen)
			if e != nil {
				return fail(e)
			}
		}
		var e error
		*mode, e = prompt("Connection mode: local, remote, or preserve (existing installation)", *mode)
		if e != nil {
			return fail(e)
		}
		if *mode != "local" && *mode != "remote" && !(*mode == "preserve" && exists) {
			return 2
		}
		fmt.Fprintf(out, "Name: %s\nListen: %s\nState: %s\nMode: %s\n", c.Name, c.Listen, s.Dir, *mode)
		answer, e := prompt("Apply setup? yes/no", "no")
		if e != nil || answer != "yes" {
			fmt.Fprintln(errOut, "Setup canceled; existing state unchanged.")
			return 1
		}
	}
	if !exists {
		if e := s.SetupLocal(c); e != nil {
			return fail(e)
		}
	}
	if e := s.Validate(); e != nil {
		return fail(e)
	}
	if *mode == "local" {
		if r, e := s.Relay(); e != nil {
			return fail(e)
		} else if r != nil {
			if e = s.SetRelayEnabled(false, false); e != nil {
				return fail(e)
			}
		}
	}
	fmt.Fprintln(out, "Local configuration ready. No listener or service was started. Identity and credentials are private.")
	if *mode == "remote" {
		retryPending := false
		for {
			relayArgs := []string{"--state-dir", s.Dir}
			if retryPending {
				relayArgs = append(relayArgs, "--resume")
			} else {
				if *invitation != "" {
					relayArgs = append(relayArgs, "--invitation-file", *invitation)
				}
				if *accepted != "" {
					relayArgs = append(relayArgs, "--accept-relay", *accepted)
				}
			}
			if code := connectRelay(relayArgs, promptIn, out, errOut, nil); code == 0 {
				break
			} else if code == 130 {
				return code
			}
			if *headless {
				fmt.Fprintln(errOut, "Remote setup incomplete. Local state is valid; use relay connect --resume or explicitly continue local-only.")
				return 1
			}
			choice, e := prompt("Remote failed: retry, another, or local", "retry")
			if e != nil {
				return fail(e)
			}
			switch choice {
			case "local":
				if r, e := s.Relay(); e != nil {
					return fail(e)
				} else if r != nil {
					if e = s.SetRelayEnabled(false, false); e != nil {
						return fail(e)
					}
				}
				fmt.Fprintln(out, "Continuing explicitly in local-only mode. Relay credentials retained disabled; pending recovery retained privately.")
				return 0
			case "retry":
				p, e := s.PendingRelay()
				if e != nil {
					return fail(e)
				}
				retryPending = p != nil
			case "another":
				if e := s.Mutate(func() error { return discardPending(s) }); e != nil {
					return fail(e)
				}
				*invitation = ""
				*accepted = ""
				retryPending = false
			default:
				return 2
			}
		}
	}
	fmt.Fprintln(out, "Next: decklined serve --state-dir DIR, then decklined pair --state-dir DIR in a private terminal. No service installed.")
	return 0
}
