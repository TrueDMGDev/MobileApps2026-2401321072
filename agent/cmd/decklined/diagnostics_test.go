package main

import (
	"bytes"
	"context"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/localcontrol"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/provision"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/enrollment"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/protocol"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"testing"
	"time"
)

func TestWizardAppliesLocalSetupAndPreservesExistingInstallation(t *testing.T) {
	var out, errOut bytes.Buffer
	dir := filepath.Join(t.TempDir(), "state")
	if code := setupCommand([]string{"--state-dir", dir}, strings.NewReader("Wizard PC\n0\n127.0.0.1:8765\nlocal\nyes\n"), &out, &errOut); code != 0 {
		t.Fatal(errOut.String())
	}
	s := provision.Store{Dir: dir}
	before, _ := s.Load()
	cert, _ := os.ReadFile(filepath.Join(dir, "certificate.pem"))
	reg := protocol.Registration{Version: 1, URL: "https://relay.example", Route: protocol.Random(16), AgentToken: protocol.Random(32), Admission: protocol.Random(32)}
	if e := s.Mutate(func() error { return s.SaveRelay(reg, before.Listen) }); e != nil {
		t.Fatal(e)
	}
	if code := setupCommand([]string{"--state-dir", dir, "--non-interactive"}, strings.NewReader(""), &out, &errOut); code != 0 {
		t.Fatal(errOut.String())
	}
	r, _ := s.Relay()
	if r.Disabled || r.Registration != reg {
		t.Fatal("repeat setup changed relay")
	}
	if code := setupCommand([]string{"--state-dir", dir}, strings.NewReader("local\nyes\n"), &out, &errOut); code != 0 {
		t.Fatal(errOut.String())
	}
	r, _ = s.Relay()
	if !r.Disabled || r.Registration != reg {
		t.Fatal("explicit local mode discarded relay credentials")
	}
	after, _ := s.Load()
	afterCert, _ := os.ReadFile(filepath.Join(dir, "certificate.pem"))
	if !reflect.DeepEqual(after, before) || !bytes.Equal(cert, afterCert) {
		t.Fatal("repeat setup changed trust")
	}
}

func TestWizardRemoteFailureOffersRetryAnotherAndLocalWithoutInternet(t *testing.T) {
	var out, errOut bytes.Buffer
	dir := filepath.Join(t.TempDir(), "state")
	i := protocol.Invitation{Version: 1, Origin: "https://offline.example", ID: protocol.Random(16), Token: protocol.Random(32), ExpiresAt: time.Now().Add(-time.Minute).UnixMilli()}
	raw, _ := i.Encode()
	file := filepath.Join(t.TempDir(), "expired-invitation")
	if e := os.WriteFile(file, []byte(raw), 0600); e != nil {
		t.Fatal(e)
	}
	input := "PC\n0\n127.0.0.1:8765\nremote\nyes\nretry\nanother\n" + raw + "\nlocal\n"
	if code := setupCommand([]string{"--state-dir", dir, "--invitation-file", file, "--accept-relay", i.Origin}, strings.NewReader(input), &out, &errOut); code != 0 {
		t.Fatal(out.String(), errOut.String())
	}
	s := provision.Store{Dir: dir}
	if e := s.Validate(); e != nil {
		t.Fatal("local state invalid after canceled remote setup", e)
	}
	if r, e := s.Relay(); e != nil || r != nil {
		t.Fatal("failed relay persisted")
	}
	if !strings.Contains(out.String(), "Continuing explicitly in local-only mode") {
		t.Fatal("fallback not demonstrated")
	}
	if strings.Contains(out.String()+errOut.String(), i.Token) {
		t.Fatal("wizard exposed invitation")
	}
}

func TestDoctorClassifiesTLSAuthenticationAndLiveStatusWithoutStateMutation(t *testing.T) {
	r := newOnboardingRelay(t, false)
	i := r.invite(t)
	registration, e := enrollment.Redeem(context.Background(), i, protocol.Random(32), r.server.Client())
	if e != nil {
		t.Fatal(e)
	}
	s := provision.Store{Dir: filepath.Join(t.TempDir(), "state")}
	if e := s.SetupLocal(provision.Settings{Name: "PC", Listen: "127.0.0.1:8765", Interface: "lo"}); e != nil {
		t.Fatal(e)
	}
	if e := s.Mutate(func() error { return s.SaveRelay(registration, "127.0.0.1:8765") }); e != nil {
		t.Fatal(e)
	}
	state, _ := os.ReadFile(filepath.Join(s.Dir, "relay.json"))
	var out, errOut bytes.Buffer
	if code := doctorWithClient([]string{"--state-dir", s.Dir}, &out, &errOut, r.server.Client()); code != 0 {
		t.Fatal(out.String(), errOut.String())
	}
	if !strings.Contains(out.String(), "OK relay registration authentication") {
		t.Fatal("authentication untested")
	}
	after, _ := os.ReadFile(filepath.Join(s.Dir, "relay.json"))
	if !bytes.Equal(state, after) {
		t.Fatal("doctor modified state")
	}
	if code := doctorWithClient([]string{"--state-dir", s.Dir}, &out, &errOut, nil); code == 0 || !strings.Contains(out.String(), "TLS certificate validation failed") {
		t.Fatal("TLS diagnosis", out.String())
	}
	registration.AgentToken = protocol.Random(32)
	s.Mutate(func() error { return s.SaveRelay(registration, "127.0.0.1:8765") })
	if code := doctorWithClient([]string{"--state-dir", s.Dir}, &out, &errOut, r.server.Client()); code == 0 || !strings.Contains(out.String(), "authorization denied") {
		t.Fatal("auth diagnosis", out.String())
	}
	stop, e := localcontrol.StartWithStatus(context.Background(), s, func() string { return "registered" })
	if e != nil {
		t.Fatal(e)
	}
	if !printLiveStatus(s, &out) || !strings.Contains(out.String(), "Live relay state: registered") {
		t.Fatal("live status")
	}
	if code := configCommand([]string{"set", "--state-dir", s.Dir, "name", "While running"}, &out, &errOut); code == 0 {
		t.Fatal("runtime mutation")
	}
	stop()
	for _, secret := range []string{i.Token, registration.AgentToken, registration.Admission} {
		if strings.Contains(out.String()+errOut.String(), secret) {
			t.Fatal("doctor secret leak")
		}
	}
}
