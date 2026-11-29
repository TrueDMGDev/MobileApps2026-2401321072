package main

import (
	"bytes"
	"context"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/provision"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/broker"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/protocol"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func TestSetupConfigDoctorOfflineAndCancellation(t *testing.T) {
	var out, errOut bytes.Buffer
	s := provision.Store{Dir: filepath.Join(t.TempDir(), "state")}
	if code := setupCommand([]string{"--state-dir", s.Dir}, strings.NewReader("\n0\n\nlocal\nno\n"), &out, &errOut); code == 0 {
		t.Fatal("canceled setup succeeded")
	}
	if _, e := os.Stat(s.Dir); !os.IsNotExist(e) {
		t.Fatal("canceled setup wrote state")
	}
	if code := setupCommand([]string{"--state-dir", s.Dir, "--non-interactive", "--name", "PC"}, strings.NewReader(""), &out, &errOut); code != 0 {
		t.Fatal(errOut.String())
	}
	before, _ := os.ReadFile(filepath.Join(s.Dir, "certificate.pem"))
	original, _ := s.Load()
	if code := setupCommand([]string{"--state-dir", s.Dir, "--non-interactive"}, strings.NewReader(""), &out, &errOut); code != 0 {
		t.Fatal(errOut.String())
	}
	after, _ := os.ReadFile(filepath.Join(s.Dir, "certificate.pem"))
	if !bytes.Equal(before, after) {
		t.Fatal("repeat setup replaced certificate")
	}
	for _, args := range [][]string{{"show"}, {"get", "name"}, {"set", "name", "Renamed"}, {"get", "listen"}, {"set", "interface", "lo"}, {"set", "also-listen", "[::1]:8765"}, {"validate"}} {
		args = append([]string{args[0], "--state-dir", s.Dir}, args[1:]...)
		if code := configCommand(args, &out, &errOut); code != 0 {
			t.Fatal(args, errOut.String())
		}
	}
	current, _ := s.Load()
	if current.ID != original.ID || current.Name != "Renamed" {
		t.Fatal("config identity")
	}
	for _, args := range [][]string{{"set", "listen", "0.0.0.0:8765"}, {"set", "listen", "192.0.2.1:8765"}, {"set", "name", ""}, {"get", "agentToken"}, {"set", "interface", "line\nbreak"}, {"set", "unknown", "value"}, {"get"}} {
		args = append([]string{args[0], "--state-dir", s.Dir}, args[1:]...)
		if code := configCommand(args, &out, &errOut); code == 0 {
			t.Fatal("invalid config accepted", args)
		}
	}
	if code := doctorCommand([]string{"--state-dir", s.Dir, "--offline"}, &out, &errOut); code != 0 {
		t.Fatal("offline doctor", out.String(), errOut.String())
	}
	// No internet, DNS or relay is needed for a fresh local installation.
	fresh := filepath.Join(t.TempDir(), "offline")
	if code := setupCommand([]string{"--state-dir", fresh, "--non-interactive", "--mode", "local", "--listen", "[::1]:8765"}, strings.NewReader(""), &out, &errOut); code != 0 {
		t.Fatal(errOut.String())
	}
	for _, args := range [][]string{{"--help"}, {"--non-interactive", "--mode", "invalid"}, {"--non-interactive", "--listen", "0.0.0.0:8765"}} {
		code := setupCommand(append(args, "--state-dir", filepath.Join(t.TempDir(), "state")), strings.NewReader(""), &out, &errOut)
		if args[0] == "--help" && code != 0 || args[0] != "--help" && code == 0 {
			t.Fatal("setup validation", args, code)
		}
	}
}

type onboardingRelay struct {
	cfg    broker.Config
	server *httptest.Server
	broker *broker.Server
}

func newOnboardingRelay(t *testing.T, loseFirst bool) *onboardingRelay {
	t.Helper()
	dir := t.TempDir()
	os.Chmod(dir, 0700)
	c := broker.Default(dir)
	ts := httptest.NewUnstartedServer(nil)
	c.PublicURL = "https://" + ts.Listener.Addr().String()
	if e := broker.Initialize(c); e != nil {
		t.Fatal(e)
	}
	b, e := broker.New(context.Background(), c)
	if e != nil {
		t.Fatal(e)
	}
	var lose atomic.Bool
	lose.Store(loseFirst)
	ts.Config.Handler = http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == protocol.RedeemPath && lose.CompareAndSwap(true, false) {
			record := httptest.NewRecorder()
			b.ServeHTTP(record, r)
			if record.Code != 200 {
				t.Error("failed to commit lost response", record.Code)
			}
			conn, _, e := w.(http.Hijacker).Hijack()
			if e == nil {
				conn.Close()
			}
			return
		}
		b.ServeHTTP(w, r)
	})
	ts.StartTLS()
	t.Cleanup(func() { b.Close(); ts.Close() })
	return &onboardingRelay{c, ts, b}
}
func (r *onboardingRelay) invite(t *testing.T) protocol.Invitation {
	t.Helper()
	i, e := broker.Invite(r.cfg, "Desktop", 5*time.Minute, time.Now())
	if e != nil {
		t.Fatal(e)
	}
	return i
}

func TestInvitationCLIRecoveryTwoAgentsAndRelayMigration(t *testing.T) {
	a := newOnboardingRelay(t, true)
	b := newOnboardingRelay(t, false)
	var out, errOut bytes.Buffer
	s := provision.Store{Dir: filepath.Join(t.TempDir(), "state")}
	if e := s.SetupLocal(provision.Settings{Name: "Desktop", Listen: "127.0.0.1:8765"}); e != nil {
		t.Fatal(e)
	}
	identity, _ := os.ReadFile(filepath.Join(s.Dir, "agent.json"))
	cert, _ := os.ReadFile(filepath.Join(s.Dir, "certificate.pem"))
	i := a.invite(t)
	encoded, _ := i.Encode()
	args := []string{"--state-dir", s.Dir, "--invitation-file", "-", "--accept-relay", i.Origin}
	if code := connectRelay(args, strings.NewReader(encoded+"\n"), &out, &errOut, a.server.Client()); code == 0 {
		t.Fatal("lost response claimed success")
	}
	p, e := s.PendingRelay()
	if e != nil || p == nil {
		t.Fatal("recovery not persisted before request")
	}
	regBefore, e := broker.LoadRegistry(a.cfg.Registry, a.cfg.MaxRegistrations)
	if e != nil || len(regBefore.Entries) != 1 {
		t.Fatal("commit not exercised")
	}
	if code := connectRelay([]string{"--state-dir", s.Dir, "--resume"}, strings.NewReader(""), &out, &errOut, a.server.Client()); code != 0 {
		t.Fatal(errOut.String())
	}
	first, e := s.Relay()
	if e != nil || first == nil {
		t.Fatal("relay not saved")
	}
	regAfter, _ := broker.LoadRegistry(a.cfg.Registry, a.cfg.MaxRegistrations)
	if len(regAfter.Entries) != 1 || regAfter.Entries[0].Route != first.Registration.Route {
		t.Fatal("recovery created duplicate")
	}
	if pending, _ := s.PendingRelay(); pending != nil {
		t.Fatal("successful invitation secret retained")
	}
	for _, op := range []string{"disconnect", "status", "reconnect"} {
		if code := relayCommand([]string{op, "--state-dir", s.Dir}, &out, &errOut); code != 0 {
			t.Fatal(errOut.String())
		}
	}
	// Independent agent, same relay, independent outer credentials.
	other := provision.Store{Dir: filepath.Join(t.TempDir(), "other")}
	if e := other.SetupLocal(provision.Settings{Name: "Second", Listen: "127.0.0.1:8766"}); e != nil {
		t.Fatal(e)
	}
	i2 := a.invite(t)
	raw, _ := i2.Encode()
	if code := connectRelay([]string{"--state-dir", other.Dir, "--accept-relay", i2.Origin}, strings.NewReader(raw+"\n"), &out, &errOut, a.server.Client()); code != 0 {
		t.Fatal(errOut.String())
	}
	second, _ := other.Relay()
	if first.Registration.Route == second.Registration.Route || first.Registration.AgentToken == second.Registration.AgentToken || first.Registration.Admission == second.Registration.Admission {
		t.Fatal("agent isolation")
	}
	// Migrate only the first agent. Its old registration must remain unchanged.
	i3 := b.invite(t)
	raw, _ = i3.Encode()
	// A valid invitation never overrides normal HTTPS trust. Failed migration
	// must retain the previously configured relay and its credentials.
	if code := connectRelay([]string{"--state-dir", s.Dir, "--accept-relay", i3.Origin}, strings.NewReader(raw+"\n"), &out, &errOut, nil); code == 0 {
		t.Fatal("untrusted relay certificate accepted")
	}
	retained, _ := s.Relay()
	if retained.Registration != first.Registration {
		t.Fatal("failed migration overwrote working credentials")
	}
	if code := connectRelay([]string{"--state-dir", s.Dir, "--resume"}, strings.NewReader(""), &out, &errOut, b.server.Client()); code != 0 {
		t.Fatal(errOut.String())
	}
	next, _ := s.Relay()
	if next.Registration.URL != b.cfg.PublicURL || next.Registration.AgentToken == first.Registration.AgentToken {
		t.Fatal("relay migration")
	}
	after, _ := os.ReadFile(filepath.Join(s.Dir, "agent.json"))
	afterCert, _ := os.ReadFile(filepath.Join(s.Dir, "certificate.pem"))
	if !bytes.Equal(identity, after) || !bytes.Equal(cert, afterCert) {
		t.Fatal("agent trust changed")
	}
	if code := configCommand([]string{"show", "--state-dir", s.Dir}, &out, &errOut); code != 0 {
		t.Fatal(errOut.String())
	}
	for _, secret := range []string{i.Token, p.Recovery, first.Registration.AgentToken, first.Registration.Admission, second.Registration.AgentToken, next.Registration.AgentToken} {
		if strings.Contains(out.String()+errOut.String(), secret) {
			t.Fatal("CLI exposed secret")
		}
	}
	if code := relayCommand([]string{"disconnect", "--state-dir", s.Dir, "--forget"}, &out, &errOut); code != 0 {
		t.Fatal(errOut.String())
	}
	if s.Validate() != nil {
		t.Fatal("local-only invalid after forget")
	}
}

func TestConnectRejectsUnapprovedOriginsBeforeSending(t *testing.T) {
	r := newOnboardingRelay(t, false)
	i := r.invite(t)
	raw, _ := i.Encode()
	s := provision.Store{Dir: filepath.Join(t.TempDir(), "state")}
	s.SetupLocal(provision.Settings{Name: "PC", Listen: "127.0.0.1:8765"})
	var out, errOut bytes.Buffer
	for _, args := range [][]string{{"--accept-relay", "https://wrong.example"}, {}, {"--destination", "127.0.0.1:22", "--accept-relay", i.Origin}} {
		args = append([]string{"--state-dir", s.Dir}, args...)
		if code := connectRelay(args, strings.NewReader(raw+"\n"), &out, &errOut, r.server.Client()); code == 0 {
			t.Fatal("unapproved/invalid connect")
		}
	}
	reg, _ := broker.LoadRegistry(r.cfg.Registry, r.cfg.MaxRegistrations)
	if len(reg.Entries) != 0 {
		t.Fatal("secret transmitted before origin approval")
	}
	if p, _ := s.PendingRelay(); p != nil {
		t.Fatal("invalid request persisted")
	}
	// Private file path is supported for automation; insecure file modes are rejected.
	path := filepath.Join(t.TempDir(), "invitation")
	os.WriteFile(path, []byte(raw+"\n"), 0644)
	if code := connectRelay([]string{"--state-dir", s.Dir, "--invitation-file", path, "--accept-relay", i.Origin}, strings.NewReader(""), &out, &errOut, r.server.Client()); code == 0 {
		t.Fatal("public invitation file accepted")
	}
	os.Chmod(path, 0600)
	if code := connectRelay([]string{"--state-dir", s.Dir, "--invitation-file", path, "--accept-relay", i.Origin}, strings.NewReader(""), &out, &errOut, r.server.Client()); code != 0 {
		t.Fatal(errOut.String())
	}
	if strings.Contains(out.String()+errOut.String(), i.Token) {
		t.Fatal("secret logged")
	}
}
