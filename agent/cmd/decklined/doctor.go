package main

import (
	"context"
	"flag"
	"fmt"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/provision"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/enrollment"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/protocol"
	"github.com/coder/websocket"
	"io"
	"net"
	"net/http"
	"net/url"
	"strings"
	"time"
)

func doctorCommand(args []string, out, errOut io.Writer) int {
	return doctorWithClient(args, out, errOut, nil)
}

// Test CA injection is scoped to controlled fixtures; no CLI trust override exists.
func doctorWithClient(args []string, out, errOut io.Writer, supplied *http.Client) int {
	s := provision.Default()
	f := flag.NewFlagSet("doctor", flag.ContinueOnError)
	f.SetOutput(errOut)
	f.StringVar(&s.Dir, "state-dir", s.Dir, "private agent state")
	offline := f.Bool("offline", false, "do not contact DNS or relay; check local state only")
	if code := parseFlags(f, args); code >= 0 {
		return code
	}
	if f.NArg() != 0 {
		return 2
	}
	failed := false
	check := func(name string, e error) {
		if e != nil {
			failed = true
			fmt.Fprintln(out, "FAIL", name+":", e)
		} else {
			fmt.Fprintln(out, "OK", name)
		}
	}
	if e := s.Validate(); e != nil {
		check("configuration / private permissions / certificate", e)
		return 1
	}
	check("configuration / private permissions / certificate and key", nil)
	c, _ := s.Load()
	finger, _ := s.Fingerprint()
	fmt.Fprintln(out, "Agent:", c.ID, "Certificate SHA-256:", finger)
	if c.Interface != "" {
		iface, e := net.InterfaceByName(c.Interface)
		if e == nil && iface.Flags&net.FlagUp == 0 {
			e = fmt.Errorf("interface down; select an available interface with config set")
		}
		check("network interface", e)
	}
	live, stateErr := liveRelayStatus(s)
	running := stateErr == nil
	if running {
		fmt.Fprintln(out, "Live relay state:", live)
	} else {
		fmt.Fprintln(out, "Agent not reachable via private control socket; live authentication is unverified. Start serve.")
	}
	for _, address := range c.Addresses() {
		if running {
			fmt.Fprintln(out, "INFO listener", address, "owned by running agent; bind probe skipped")
			continue
		}
		ln, e := net.Listen("tcp", address)
		if e == nil {
			ln.Close()
		}
		check("listen address/port "+address, e)
	}
	r, _ := s.Relay()
	if r == nil || r.Disabled {
		fmt.Fprintln(out, "INFO local-only mode; relay", map[bool]string{true: "disabled (credentials retained)", false: "not configured"}[r != nil])
		if failed {
			return 1
		}
		return 0
	}
	fmt.Fprintln(out, "INFO remote enabled:", r.Registration.URL, "(credentials redacted)")
	if *offline {
		fmt.Fprintln(out, "UNVERIFIED relay DNS, TLS, health and authentication (--offline)")
		if failed {
			return 1
		}
		return 0
	}
	ctx, end := context.WithTimeout(context.Background(), 20*time.Second)
	defer end()
	u, _ := url.Parse(r.Registration.URL)
	_, e := net.DefaultResolver.LookupIPAddr(ctx, u.Hostname())
	check("relay DNS", e)
	if e != nil {
		return 1
	}
	port := u.Port()
	if port == "" {
		port = "443"
	}
	conn, e := (&net.Dialer{Timeout: 3 * time.Second}).DialContext(ctx, "tcp", net.JoinHostPort(u.Hostname(), port))
	if e == nil {
		fmt.Fprintln(out, "INFO outbound source:", conn.LocalAddr(), "— if unexpected, check VPN/subnet routes; no settings changed")
		conn.Close()
	} else {
		check("relay reachability", enrollment.Classify(e))
		return 1
	}
	client := enrollment.Client()
	if supplied != nil {
		*client = *supplied
		client.Timeout = 10 * time.Second
		client.CheckRedirect = func(*http.Request, []*http.Request) error { return enrollment.ErrRedirect }
	}
	defer client.CloseIdleConnections()
	for _, path := range []string{"/healthz", "/readyz"} {
		q, _ := http.NewRequestWithContext(ctx, "GET", strings.TrimSuffix(r.Registration.URL, "/")+path, nil)
		response, err := client.Do(q)
		if err != nil {
			check("relay HTTPS "+path, enrollment.Classify(err))
			return 1
		}
		_, _ = io.Copy(io.Discard, io.LimitReader(response.Body, 1024))
		response.Body.Close()
		if response.StatusCode != 200 {
			err = fmt.Errorf("HTTP %d; check relay service and private registry", response.StatusCode)
		}
		check("verified HTTPS "+path, err)
	}
	if !running {
		// A short authenticated control connection checks credentials without
		// enrollment, registry writes or application access; no connector is run.
		h := http.Header{"Authorization": []string{"Bearer " + r.Registration.AgentToken}}
		ws, response, err := websocket.Dial(ctx, protocol.WS(r.Registration.URL, protocol.AgentPath(r.Registration.Route)), &websocket.DialOptions{HTTPClient: client, HTTPHeader: h})
		if err == nil {
			ws.CloseNow()
			check("relay registration authentication", nil)
		} else if response != nil {
			response.Body.Close()
			if response.StatusCode == 403 || response.StatusCode == 401 {
				check("relay registration authentication", enrollment.ErrDenied)
			} else {
				check("relay registration authentication", fmt.Errorf("HTTP %d; route already active, relay capacity or protocol failure", response.StatusCode))
			}
		} else {
			check("relay registration authentication", enrollment.Classify(err))
		}
	} else {
		if live == "registered" {
			check("live relay registration authentication", nil)
		} else {
			check("live relay registration authentication", fmt.Errorf("connector state: %s; inspect serve status or retry when connected", live))
		}
		fmt.Fprintln(out, "INFO duplicate control probe skipped")
	}
	if failed {
		return 1
	}
	return 0
}
