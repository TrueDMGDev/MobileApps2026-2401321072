package main

import (
	"bytes"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/actions"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/controls"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/provision"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestActionCLILocalWorkflowPermissionsAndIdentityPreservation(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "agent")
	s := provision.Store{Dir: dir}
	if e := s.SetupLocal(provision.Settings{Name: "Synthetic CLI agent", Listen: "127.0.0.1:8765"}); e != nil {
		t.Fatal(e)
	}
	identity, _ := os.ReadFile(filepath.Join(dir, "agent.json"))
	cert, _ := os.ReadFile(filepath.Join(dir, "certificate.pem"))
	toolDir := t.TempDir()
	t.Setenv("PATH", toolDir)
	t.Setenv("XDG_DATA_HOME", toolDir)
	t.Setenv("XDG_DATA_DIRS", toolDir)
	os.Mkdir(filepath.Join(toolDir, "applications"), 0700)
	os.WriteFile(filepath.Join(toolDir, "applications", "fixture.desktop"), []byte("[Desktop Entry]\nType=Application\nName=CLI Fixture\nExec=/bin/true\n"), 0600)
	var out, errOut bytes.Buffer
	command := func(expected int, args ...string) {
		t.Helper()
		out.Reset()
		errOut.Reset()
		all := append(args, "--state-dir", dir)
		if code := run(all, &out, &errOut); code != expected {
			t.Fatalf("command %s: exit %d want %d (%s)", args[0], code, expected, errOut.String())
		}
	}
	command(0, "actions", "add", "--id", "cli.action", "--name", "CLI Action", "--type", "command", "--exec", "/bin/true", "--arg", "literal; $(not-evaluated)", "--enable")
	command(2, "actions", "add", "--id", "cli.action", "--name", "Duplicate", "--type", "command", "--exec", "/bin/true")
	command(0, "actions", "list")
	if !strings.Contains(out.String(), "cli.action") {
		t.Fatal("action absent")
	}
	command(0, "actions", "show", "--id", "cli.action")
	if !strings.Contains(out.String(), "literal; $(not-evaluated)") {
		t.Fatal("local argument representation")
	}
	command(0, "actions", "discover")
	if !strings.Contains(out.String(), "fixture.desktop") {
		t.Fatal("discovery")
	}
	p, e := s.CreatePairing("", time.Now())
	if e != nil {
		t.Fatal(e)
	}
	client, e := s.Enroll(provision.EnrollmentRequest{AgentID: p.AgentID, SessionID: p.SessionID, Secret: p.Secret, ClientName: "Synthetic CLI phone"}, time.Now())
	if e != nil {
		t.Fatal(e)
	}
	command(2, "clients", "grant", "--client", "legacy", "--action", "cli.action")
	command(0, "clients", "grant", "--client", client.ClientID, "--action", "cli.action")
	command(0, "clients", "permissions", "--client", client.ClientID)
	if !strings.Contains(out.String(), "cli.action") || strings.Contains(out.String(), client.Token) {
		t.Fatal("permission inspection")
	}
	for _, perm := range controls.Permissions {
		command(0, "clients", "grant", "--client", client.ClientID, "--permission", perm, "--target", "player")
		if !(controls.Policy{Store: actions.Store{Dir: dir}}).Allowed(client.ClientID, perm, "player") {
			t.Fatal("media grant absent")
		}
		command(0, "clients", "permissions", "--client", client.ClientID)
		if !strings.Contains(out.String(), perm) || strings.Contains(out.String(), client.Token) {
			t.Fatal("permission inspection")
		}
		command(0, "clients", "revoke-permission", "--client", client.ClientID, "--permission", perm, "--target", "player")
	}
	command(2, "clients", "grant", "--client", "legacy", "--permission", "media.control")
	command(2, "clients", "grant", "--client", client.ClientID, "--permission", "shell")
	command(2, "clients", "grant", "--client", client.ClientID, "--permission", "media.control", "--action", "cli.action")
	command(0, "actions", "edit", "--id", "cli.action", "--name", "Renamed")
	store := actions.Store{Dir: dir}
	if !store.Allowed(client.ClientID, "cli.action") {
		t.Fatal("metadata edit lost grant")
	}
	command(0, "actions", "edit", "--id", "cli.action", "--arg", "changed")
	if store.Allowed(client.ClientID, "cli.action") {
		t.Fatal("execution edit retained grant")
	}
	command(0, "clients", "grant", "--client", client.ClientID, "--action", "cli.action")
	command(0, "clients", "revoke-permission", "--client", client.ClientID, "--action", "cli.action")
	if store.Allowed(client.ClientID, "cli.action") {
		t.Fatal("permission not revoked")
	}
	command(0, "actions", "edit", "--id", "cli.action", "--clear-args")
	rArgs, _ := store.Read()
	if len(rArgs.Actions[0].Arguments) != 0 {
		t.Fatal("arguments not cleared")
	}
	command(0, "actions", "edit", "--id", "cli.action", "--type", "url", "--url", "https://example.invalid/")
	command(0, "actions", "edit", "--id", "cli.action", "--type", "system", "--system", "shutdown")
	rPower, _ := store.Read()
	if rPower.Actions[0].Enabled || !rPower.Actions[0].Confirmation {
		t.Fatal("type edit bypassed power opt-in")
	}
	command(0, "actions", "disable", "--id", "cli.action")
	command(0, "actions", "enable", "--id", "cli.action")
	command(0, "actions", "add", "--id", "power", "--name", "Mock power definition only", "--type", "system", "--system", "shutdown")
	r, _ := store.Read()
	for _, d := range r.Actions {
		if d.ID == "power" && (d.Enabled || !d.Confirmation) {
			t.Fatal("unsafe power default")
		}
	}
	command(2, "actions", "add", "--id", "bad-power", "--name", "Power", "--type", "system", "--system", "restart", "--enable")
	command(2, "actions", "edit", "--id", "power", "--confirm=false")
	for _, op := range []string{"show", "enable", "disable", "remove", "edit"} {
		command(2, "actions", op, "--id", "missing")
	}
	command(2, "actions", "unknown")
	command(2, "actions", "add", "--name", "Bad", "--type", "command", "--exec", "relative")
	command(2, "actions", "add", "trailing")
	command(0, "actions", "remove", "--id", "cli.action")
	after, _ := os.ReadFile(filepath.Join(dir, "agent.json"))
	afterCert, _ := os.ReadFile(filepath.Join(dir, "certificate.pem"))
	if !bytes.Equal(identity, after) || !bytes.Equal(cert, afterCert) || !s.Authorized(client.Token) {
		t.Fatal("action management changed identity or client")
	}
}
func TestInteractiveActionCLIAndFailureMessages(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "agent")
	s := provision.Store{Dir: dir}
	s.SetupLocal(provision.Settings{Name: "Fixture", Listen: "127.0.0.1:8765"})
	var out, errOut bytes.Buffer
	for _, item := range []struct {
		input string
		valid bool
	}{{"command\nInteractive\n/bin/true\nliteral; $HOME\n\nno\n", true}, {"url\nWebsite\nhttps://example.invalid/\nyes\n", true}, {"application\nApp\nfixture.desktop\nno\n", true}, {"shortcut\nKey\nctrl+t\nno\n", true}, {"system\nLock\nlock\nyes\n", true}, {"command\nIncomplete\n", false}} {
		code := actionCommand([]string{"add", "--state-dir", dir}, strings.NewReader(item.input), &out, &errOut)
		if (code == 0) != item.valid {
			t.Fatal("interactive configuration result", code, errOut.String())
		}
	}
	if code := actionCommand(nil, strings.NewReader(""), &out, &errOut); code != 0 {
		t.Fatal(code)
	}
	for _, args := range [][]string{{"add", "--help"}, {"add", "--unknown"}, {"show", "--state-dir", "/definitely/unprovisioned"}} {
		actionCommand(args, strings.NewReader(""), &out, &errOut)
	}
}

func TestInteractiveArgumentsPreserveLiteralWhitespace(t *testing.T) {
	d := actions.Definition{}
	var out bytes.Buffer
	if err := actionPrompt(&d, strings.NewReader("command\nLiteral\n/bin/true\n  spaced argument  \n\nno\n"), &out); err != nil {
		t.Fatal(err)
	}
	if len(d.Arguments) != 1 || d.Arguments[0] != "  spaced argument  " {
		t.Fatal("interactive argument changed", d.Arguments)
	}
}
