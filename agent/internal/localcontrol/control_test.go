package localcontrol

import (
	"context"
	"errors"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/provision"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func TestPrivateCoordinationAndLifetimeLock(t *testing.T) {
	s := provision.Store{Dir: filepath.Join(t.TempDir(), "s")}
	if _, e := s.Initialize(provision.Settings{Name: "Fixture", Listen: "127.0.0.1:8443"}); e != nil {
		t.Fatal(e)
	}
	var p provision.Pairing
	if Request(context.Background(), s, "/pair", map[string]string{"endpoint": "https://127.0.0.1:8443"}, &p) == nil {
		t.Fatal("agent absence ignored")
	}
	stop, e := Start(context.Background(), s)
	if e != nil {
		t.Fatal(e)
	}
	defer stop()
	st, e := os.Stat(socket(s))
	if e != nil || st.Mode().Perm() != 0600 {
		t.Fatal("socket permissions")
	}
	if other, e := Start(context.Background(), s); e == nil {
		other()
		t.Fatal("duplicate agent")
	}
	if e = Request(context.Background(), s, "/pair", map[string]string{"endpoint": "https://127.0.0.1:8443"}, &p); e != nil {
		t.Fatal(e)
	}
	if e = Request(context.Background(), s, "/cancel", map[string]string{"sessionId": p.SessionID}, nil); e != nil {
		t.Fatal(e)
	}
	if _, e = s.Enroll(provision.EnrollmentRequest{AgentID: p.AgentID, SessionID: p.SessionID, Secret: p.Secret, ClientName: "Fixture"}, time.Now()); e == nil {
		t.Fatal("cancel ignored")
	}
}

func TestNoArgumentPairingAndActionableErrors(t *testing.T) {
	s := provision.Store{Dir: filepath.Join(t.TempDir(), "s")}
	if e := s.SetupLocal(provision.Settings{Name: "Fixture", Listen: "[::1]:8765", AlsoListen: []string{"127.0.0.1:9443"}}); e != nil {
		t.Fatal(e)
	}
	stop, e := Start(context.Background(), s)
	if e != nil {
		t.Fatal(e)
	}
	var p provision.Pairing
	if e = Request(context.Background(), s, "/pair", map[string]any{}, &p); e != nil || p.Endpoints[0].URL != "https://[::1]:8765/" {
		t.Fatal("no-argument pairing failed", e)
	}
	if e = Request(context.Background(), s, "/pair", map[string]string{"endpoint": "https://127.0.0.1:22"}, &p); !errors.Is(e, provision.ErrPairingEndpoint) {
		t.Fatal("invalid endpoint error", e)
	}
	for range 3 {
		if e = Request(context.Background(), s, "/pair", map[string]any{}, &p); e != nil {
			t.Fatal(e)
		}
	}
	if e = Request(context.Background(), s, "/pair", map[string]any{}, &p); !errors.Is(e, provision.ErrPairingLimit) {
		t.Fatal("pairing limit error", e)
	}
	stop()
	if e = Request(context.Background(), s, "/pair", map[string]any{}, &p); e == nil {
		t.Fatal("stopped agent accepted")
	}
}
