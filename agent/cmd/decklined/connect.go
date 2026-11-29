package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/localcontrol"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/provision"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/broker"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/enrollment"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/protocol"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"time"
)

func discardPending(s provision.Store) error {
	e := os.Remove(filepath.Join(s.Dir, "relay-pending.json"))
	if os.IsNotExist(e) {
		return nil
	}
	if e != nil {
		return e
	}
	d, e := os.Open(s.Dir)
	if e != nil {
		return e
	}
	defer d.Close()
	return d.Sync()
}
func connectRelay(args []string, in io.Reader, out, errOut io.Writer, testClient *http.Client) int {
	in = newPromptInput(in)
	s := provision.Default()
	f := flag.NewFlagSet("relay connect", flag.ContinueOnError)
	f.SetOutput(errOut)
	f.StringVar(&s.Dir, "state-dir", s.Dir, "private state directory")
	file := f.String("invitation-file", "", "private file or - for stdin; omission prompts for masked invitation")
	accepted := f.String("accept-relay", "", "explicitly authorize this exact canonical HTTPS origin (required headless)")
	destination := f.String("destination", "", "own API listener, defaults to primary listen address")
	resume := f.Bool("resume", false, "retry the privately persisted pending request, including after a lost response (10-minute recovery)")
	if code := parseFlags(f, args); code >= 0 {
		return code
	}
	if f.NArg() != 0 || (*resume && (*file != "" || *accepted != "" || *destination != "")) {
		return 2
	}
	fail := func(e error) int { fmt.Fprintln(errOut, e); return 1 }
	e := s.Mutate(func() error {
		settings, e := s.Load()
		if e != nil {
			return e
		}
		pending, e := s.PendingRelay()
		if e != nil {
			return e
		}
		if *resume {
			if pending == nil {
				return errors.New("no pending redemption; provide a fresh invitation")
			}
		} else {
			if pending != nil {
				return errors.New("pending redemption retained; retry relay connect --resume, or use relay disconnect --forget before choosing another invitation")
			}
			var raw string
			if *file != "" && *file != "-" {
				b, e := broker.ReadPrivate(*file, 2048)
				if e != nil {
					return errors.New("cannot read private invitation file (0600 required)")
				}
				raw = strings.TrimSpace(string(b))
			} else {
				raw, e = privateLine(in, out, "Paste the private relay invitation (input masked on a terminal):")
				if e != nil {
					return e
				}
			}
			i, e := protocol.ParseInvitation(raw)
			if e != nil {
				return errors.New("invalid invitation format or HTTPS origin")
			}
			if time.Now().UnixMilli() >= i.ExpiresAt {
				return errors.New("invitation expired; obtain a fresh invitation from the operator")
			}
			fmt.Fprintln(out, "Destination relay:", i.Origin, "— operator can see connection metadata and deny service; inner agent TLS remains pinned.")
			if *accepted != i.Origin {
				if *accepted != "" {
					return errors.New("invitation origin differs from --accept-relay; no request sent")
				}
				// Only a terminal may grant authorization interactively. Headless
				// callers must name the exact nonsecret destination explicitly.
				if !isTerminalInput(in) {
					return errors.New("headless redemption requires --accept-relay with the exact invitation origin")
				}
				answer, e := privateLine(in, out, "Authorize this relay? Type its complete HTTPS origin:")
				if e != nil {
					return e
				}
				if answer != i.Origin {
					return errors.New("relay authorization canceled; no request sent")
				}
			}
			if *destination == "" {
				*destination = settings.Listen
			}
			allowed := false
			for _, a := range settings.Addresses() {
				if a == *destination {
					allowed = true
				}
			}
			if !allowed {
				return errors.New("destination must be one of this agent's API listeners")
			}
			pending = &provision.PendingRelay{Invitation: i, Recovery: protocol.Random(32), Destination: *destination}
			if e = s.SavePendingRelay(*pending); e != nil {
				return e
			}
		}
		// Crash-safe ordering: recovery capability is durable BEFORE the first
		// request. Existing relay config stays usable until the new one is saved.
		reg, e := enrollment.Redeem(context.Background(), pending.Invitation, pending.Recovery, testClient)
		if e != nil {
			return e
		}
		return s.CompletePendingRelay(reg, pending.Destination)
	})
	if e != nil {
		if errors.Is(e, errInputCanceled) {
			fmt.Fprintln(errOut, e)
			return 130
		}
		return fail(e)
	}
	fmt.Fprintln(out, "Relay credentials saved privately. Identity, certificate, clients and LAN listeners preserved. Restart serve; securely re-pair the existing Android profile to update relay information.")
	return 0
}
func printLiveStatus(s provision.Store, out io.Writer) bool {
	state, e := liveRelayStatus(s)
	if e != nil {
		fmt.Fprintln(out, "Agent not reachable via private control socket; live authentication is unverified. Start serve.")
		return false
	}
	fmt.Fprintln(out, "Live relay state:", state)
	return true
}
func liveRelayStatus(s provision.Store) (string, error) {
	var status struct {
		Relay string `json:"relay"`
	}
	if e := localcontrol.Request(context.Background(), s, "/status", struct{}{}, &status); e != nil {
		return "", e
	}
	return status.Relay, nil
}
