// Package localcontrol coordinates explicit local QR operations over a private Unix socket.
package localcontrol

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/provision"
	"io"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"syscall"
	"time"
)

func socket(s provision.Store) string { return filepath.Join(s.Dir, "control.sock") }
func Start(ctx context.Context, s provision.Store) (func(), error) {
	return StartWithStatus(ctx, s, func() string { return "unknown" })
}
func StartWithStatus(ctx context.Context, s provision.Store, status func() string) (func(), error) {
	if _, e := s.Load(); e != nil {
		return nil, e
	}
	// The lifetime lock makes stale socket cleanup safe and prevents two agents using one state.
	f, e := os.OpenFile(filepath.Join(s.Dir, "serve.lock"), os.O_CREATE|os.O_RDWR|syscall.O_NOFOLLOW, 0600)
	if e != nil {
		return nil, provision.ErrStore
	}
	if e = syscall.Flock(int(f.Fd()), syscall.LOCK_EX|syscall.LOCK_NB); e != nil {
		f.Close()
		return nil, errors.New("agent already running with this state")
	}
	release := func() { syscall.Flock(int(f.Fd()), syscall.LOCK_UN); f.Close() }
	if st, e := os.Lstat(socket(s)); e == nil {
		if st.Mode()&os.ModeSocket == 0 {
			release()
			return nil, provision.ErrStore
		}
		if e = os.Remove(socket(s)); e != nil {
			release()
			return nil, provision.ErrStore
		}
	}
	ln, e := net.Listen("unix", socket(s))
	if e != nil {
		release()
		return nil, errors.New("cannot open local control socket; use a shorter private state path")
	}
	if os.Chmod(socket(s), 0600) != nil {
		ln.Close()
		release()
		return nil, provision.ErrStore
	}
	server := &http.Server{ReadHeaderTimeout: time.Second, ReadTimeout: 2 * time.Second, WriteTimeout: 2 * time.Second, IdleTimeout: time.Second, MaxHeaderBytes: 1024}
	server.Handler = http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != "POST" || r.URL.RawQuery != "" {
			w.WriteHeader(405)
			return
		}
		var q struct {
			Endpoint   string `json:"endpoint"`
			DirectOnly bool   `json:"directOnly"`
			SessionID  string `json:"sessionId"`
		}
		d := json.NewDecoder(http.MaxBytesReader(w, r.Body, 512))
		d.DisallowUnknownFields()
		if d.Decode(&q) != nil || d.Decode(new(any)) != io.EOF {
			w.WriteHeader(400)
			return
		}
		switch r.URL.Path {
		case "/status":
			w.Header().Set("Cache-Control", "no-store")
			_ = json.NewEncoder(w).Encode(map[string]string{"relay": status()})
		case "/pair":
			p, e := s.CreatePairing(q.Endpoint, time.Now())
			if e == nil {
				p, e = s.RelayPairing(p, q.DirectOnly)
			}
			if e != nil {
				s.CancelPairing(p.SessionID)
				code := "pairing_unavailable"
				if errors.Is(e, provision.ErrPairingEndpoint) {
					code = "invalid_endpoint"
				}
				if errors.Is(e, provision.ErrPairingLimit) {
					code = "pairing_limit"
				}
				w.Header().Set("Content-Type", "application/json")
				w.WriteHeader(400)
				_ = json.NewEncoder(w).Encode(map[string]string{"error": code})
				return
			}
			w.Header().Set("Cache-Control", "no-store")
			_ = json.NewEncoder(w).Encode(p)
		case "/cancel":
			if s.CancelPairing(q.SessionID) != nil {
				w.WriteHeader(400)
			}
		default:
			w.WriteHeader(404)
		}
	})
	go func() { _ = server.Serve(ln) }()
	stop := func() { server.Close(); ln.Close(); os.Remove(socket(s)); release() }
	return stop, nil
}
func Request(ctx context.Context, s provision.Store, route string, q any, out any) error {
	if _, e := s.Load(); e != nil {
		return e
	}
	client := &http.Client{Timeout: 3 * time.Second, Transport: &http.Transport{DialContext: func(ctx context.Context, _, _ string) (net.Conn, error) {
		return (&net.Dialer{}).DialContext(ctx, "unix", socket(s))
	}}}
	defer client.CloseIdleConnections()
	b, _ := json.Marshal(q)
	r, e := http.NewRequestWithContext(ctx, "POST", "http://local"+route, bytes.NewReader(b))
	if e != nil {
		return e
	}
	response, e := client.Do(r)
	if e != nil {
		return errors.New("agent is not running; start decklined serve with this --state-dir, then retry pair")
	}
	defer response.Body.Close()
	if response.StatusCode != 200 {
		var failure struct {
			Error string `json:"error"`
		}
		if json.NewDecoder(io.LimitReader(response.Body, 256)).Decode(&failure) == nil {
			switch failure.Error {
			case "invalid_endpoint":
				return provision.ErrPairingEndpoint
			case "pairing_limit":
				return provision.ErrPairingLimit
			case "pairing_unavailable":
				return errors.New("pairing unavailable; validate private state and relay configuration using decklined config validate --state-dir DIR")
			}
		}
		return errors.New("local operation rejected; verify provisioned endpoint or cancel/wait for active sessions")
	}
	if out != nil {
		return json.NewDecoder(io.LimitReader(response.Body, 4096)).Decode(out)
	}
	return nil
}
