package provision

import (
	"bytes"
	"os"
	"path/filepath"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func enrollmentStore(t *testing.T) (Store, string) {
	t.Helper()
	s := Store{filepath.Join(t.TempDir(), "state")}
	legacy, e := s.Initialize(Settings{Name: "Fixture", Listen: "127.0.0.1:8443"})
	if e != nil {
		t.Fatal(e)
	}
	return s, legacy
}
func request(p Pairing, name string) EnrollmentRequest {
	return EnrollmentRequest{p.AgentID, p.SessionID, p.Secret, name}
}
func TestEnrollmentLifetimeConcurrencyAndIsolation(t *testing.T) {
	s, legacy := enrollmentStore(t)
	now := time.Now()
	p, e := s.CreatePairing("https://127.0.0.1:8443", now)
	if e != nil {
		t.Fatal(e)
	}
	if len(p.Secret) != 43 || len(p.SessionID) != 22 || p.ExpiresAt != now.Add(120*time.Second).UnixMilli() {
		t.Fatal("entropy/expiry")
	}
	bad := request(p, "A")
	bad.Secret = "x" + bad.Secret[1:]
	if _, e = s.Enroll(bad, now); e == nil {
		t.Fatal("invalid secret accepted")
	}
	var wins atomic.Int32
	var first Issued
	var mu sync.Mutex
	var wg sync.WaitGroup
	for range 20 {
		wg.Add(1)
		go func() {
			defer wg.Done()
			c, e := s.Enroll(request(p, "A"), now)
			if e == nil {
				wins.Add(1)
				mu.Lock()
				first = c
				mu.Unlock()
			}
		}()
	}
	wg.Wait()
	if wins.Load() != 1 || !s.Authorized(first.Token) || !s.Authorized(legacy) {
		t.Fatal("not atomic or broke legacy")
	}
	p2, e := s.CreatePairing("https://127.0.0.1:8443", now)
	if e != nil {
		t.Fatal(e)
	}
	second, e := s.Enroll(request(p2, "B"), now)
	if e != nil {
		t.Fatal(e)
	}
	if first.ClientID == second.ClientID || first.Token == second.Token {
		t.Fatal("credentials reused")
	}
	reopened := Store{s.Dir}
	if !reopened.Authorized(second.Token) {
		t.Fatal("restart lost credential")
	}
	b, e := os.ReadFile(filepath.Join(s.Dir, "clients.json"))
	if e != nil || bytes.Contains(b, []byte(first.Token)) || bytes.Contains(b, []byte(p2.Secret)) {
		t.Fatal("plaintext secret persisted")
	}
	clients, e := s.Clients()
	if e != nil || len(clients) != 2 || clients[0].Hash != "" {
		t.Fatal("client metadata")
	}
	if s.RevokeClient(first.ClientID) != nil || s.Authorized(first.Token) || !s.Authorized(second.Token) || !s.Authorized(legacy) {
		t.Fatal("independent revocation")
	}
	if s.Revoke() != nil || s.Authorized(legacy) || !s.Authorized(second.Token) {
		t.Fatal("legacy revocation affected independent credential")
	}
}
func TestExpiredCanceledBoundedAndWrongPurpose(t *testing.T) {
	s, _ := enrollmentStore(t)
	now := time.Now()
	p, _ := s.CreatePairing("https://127.0.0.1:8443", now)
	if _, e := s.Enroll(request(p, "A"), now.Add(120*time.Second)); e == nil {
		t.Fatal("expired accepted")
	}
	p, _ = s.CreatePairing("https://127.0.0.1:8443", now)
	if s.CancelPairing(p.SessionID) != nil {
		t.Fatal("cancel")
	}
	if _, e := s.Enroll(request(p, "A"), now); e == nil {
		t.Fatal("canceled accepted")
	}
	p, _ = s.CreatePairing("https://127.0.0.1:8443", now)
	q := request(p, "A")
	q.AgentID = "other"
	if _, e := s.Enroll(q, now); e == nil {
		t.Fatal("wrong agent")
	}
	for range 4 {
		_, _ = s.CreatePairing("https://127.0.0.1:8443", now)
	}
	if _, e := s.CreatePairing("https://127.0.0.1:8443", now); e == nil {
		t.Fatal("unbounded sessions")
	}
	if _, e := s.CreatePairing("https://evil.example:8443", now); e == nil {
		t.Fatal("unconfigured endpoint")
	}
}
func TestReconfigurePreservesStableIdentityAndLegacy(t *testing.T) {
	s, legacy := enrollmentStore(t)
	before, _ := s.Load()
	finger, _ := s.Fingerprint()
	if e := s.Reconfigure(Settings{Name: "Renamed", Listen: "127.0.0.1:9443"}); e != nil {
		t.Fatal(e)
	}
	after, _ := s.Load()
	next, _ := s.Fingerprint()
	if after.ID != before.ID || after.Listen == before.Listen || finger == next || !s.Authorized(legacy) {
		t.Fatal("reconfigure identity/credential")
	}
}

func TestClientRegistryIsBounded(t *testing.T) {
	s, _ := enrollmentStore(t)
	now := time.Now()
	for range MaxClients {
		p, e := s.CreatePairing("https://127.0.0.1:8443", now)
		if e != nil {
			t.Fatal(e)
		}
		if _, e = s.Enroll(request(p, "Fixture"), now); e != nil {
			t.Fatal(e)
		}
	}
	p, e := s.CreatePairing("https://127.0.0.1:8443", now)
	if e != nil {
		t.Fatal(e)
	}
	if _, e = s.Enroll(request(p, "Overflow"), now); e == nil {
		t.Fatal("unbounded clients")
	}
	clients, e := s.Clients()
	if e != nil || len(clients) != MaxClients {
		t.Fatal("registry changed on rejected enrollment")
	}
}
