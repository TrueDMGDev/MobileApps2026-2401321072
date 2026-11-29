package localcontrol

import (
	"context"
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
