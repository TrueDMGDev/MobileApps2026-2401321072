package provision

import (
	"bytes"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/protocol"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func stateHashes(t *testing.T, s Store) map[string][]byte {
	t.Helper()
	m := map[string][]byte{}
	for _, name := range []string{"agent.json", "certificate.pem", "key.pem", "token.sha256", "clients.json"} {
		b, e := os.ReadFile(filepath.Join(s.Dir, name))
		if e == nil {
			m[name] = b
		} else if !os.IsNotExist(e) {
			t.Fatal(e)
		}
	}
	return m
}
func TestAtomicLocalSetupAndNonDestructiveConfiguration(t *testing.T) {
	s := Store{filepath.Join(t.TempDir(), "state")}
	c := Settings{Name: "Desktop", Listen: "127.0.0.1:8765"}
	if e := s.SetupLocal(c); e != nil {
		t.Fatal(e)
	}
	if e := s.Validate(); e != nil {
		t.Fatal(e)
	}
	p, e := s.CreatePairing("https://127.0.0.1:8765", time.Now())
	if e != nil {
		t.Fatal(e)
	}
	issued, e := s.Enroll(EnrollmentRequest{AgentID: p.AgentID, SessionID: p.SessionID, Secret: p.Secret, ClientName: "Phone"}, time.Now())
	if e != nil {
		t.Fatal(e)
	}
	before := stateHashes(t, s)
	if e := s.SetupLocal(c); e == nil {
		t.Fatal("existing installation replaced")
	}
	c.Name = "Renamed"
	c.Listen = "[::1]:8766"
	if e := s.UpdateSettings(c); e != nil {
		t.Fatal(e)
	}
	after := stateHashes(t, s)
	for _, name := range []string{"certificate.pem", "key.pem", "token.sha256", "clients.json"} {
		if !bytes.Equal(before[name], after[name]) {
			t.Fatal("trust changed:", name)
		}
	}
	settings, _ := s.Load()
	if settings.ID != p.AgentID || !s.Authorized(issued.Token) {
		t.Fatal("identity/client not preserved")
	}
	before = stateHashes(t, s)
	c.Listen = "192.0.2.1:8765"
	if e := s.UpdateSettings(c); e == nil {
		t.Fatal("silent certificate replacement")
	}
	for name, want := range before {
		if !bytes.Equal(want, stateHashes(t, s)[name]) {
			t.Fatal("invalid config partially persisted")
		}
	}
	unsafe := Store{filepath.Join(t.TempDir(), "unsafe")}
	if e := unsafe.SetupLocal(Settings{Name: "Bad", Listen: "0.0.0.0:1"}); e == nil {
		t.Fatal("invalid setup")
	}
	if _, e := os.Stat(unsafe.Dir); !os.IsNotExist(e) {
		t.Fatal("failed setup published state")
	}
	os.Chmod(filepath.Join(s.Dir, "key.pem"), 0644)
	if s.Validate() == nil {
		t.Fatal("unsafe permission accepted")
	}
}

func TestRelayDisableReconnectPendingAndMigrationPreserveCredentials(t *testing.T) {
	s := Store{filepath.Join(t.TempDir(), "state")}
	if e := s.SetupLocal(Settings{Name: "Desktop", Listen: "127.0.0.1:8765"}); e != nil {
		t.Fatal(e)
	}
	before := stateHashes(t, s)
	a := protocol.Registration{Version: 1, URL: "https://a.example", Route: protocol.Random(16), AgentToken: protocol.Random(32), Admission: protocol.Random(32)}
	if e := s.Mutate(func() error { return s.SaveRelay(a, "127.0.0.1:8765") }); e != nil {
		t.Fatal(e)
	}
	if e := s.SetRelayEnabled(false, false); e != nil {
		t.Fatal(e)
	}
	r, e := s.Relay()
	if e != nil || !r.Disabled || r.Registration != a {
		t.Fatal("disable destroyed credentials")
	}
	p, e := s.CreatePairing("https://127.0.0.1:8765", time.Now())
	if e != nil {
		t.Fatal(e)
	}
	direct, e := s.RelayPairing(p, false)
	if e != nil || direct.Version != 1 || direct.Relay != nil {
		t.Fatal("disabled relay in QR")
	}
	if e := s.SetRelayEnabled(true, false); e != nil {
		t.Fatal(e)
	}
	remote, e := s.RelayPairing(p, false)
	if e != nil || remote.Version != 2 || remote.Relay.Admission != a.Admission {
		t.Fatal("QR compatibility")
	}
	i := protocol.Invitation{Version: 1, Origin: "https://b.example", ID: protocol.Random(16), Token: protocol.Random(32), ExpiresAt: time.Now().Add(time.Minute).UnixMilli()}
	pending := PendingRelay{i, protocol.Random(32), "127.0.0.1:8765"}
	if e := s.Mutate(func() error { return s.SavePendingRelay(pending) }); e != nil {
		t.Fatal(e)
	}
	read, e := s.PendingRelay()
	if e != nil || *read != pending {
		t.Fatal("durable recovery")
	}
	b := protocol.Registration{Version: 1, URL: i.Origin, Route: protocol.Random(16), AgentToken: protocol.Random(32), Admission: protocol.Random(32)}
	if e := s.Mutate(func() error { return s.CompletePendingRelay(b, pending.Destination) }); e != nil {
		t.Fatal(e)
	}
	if p, e := s.PendingRelay(); e != nil || p != nil {
		t.Fatal("pending secret retained after success")
	}
	r, e = s.Relay()
	if e != nil || r.Registration != b {
		t.Fatal("relay migration")
	}
	for name, want := range before {
		if !bytes.Equal(want, stateHashes(t, s)[name]) {
			t.Fatal("relay changed installation:", name)
		}
	}
	if e := s.SetRelayEnabled(false, true); e != nil {
		t.Fatal(e)
	}
	if r, e := s.Relay(); e != nil || r != nil {
		t.Fatal("forget")
	}
	if s.Validate() != nil {
		t.Fatal("LAN invalid after forget")
	}
}
