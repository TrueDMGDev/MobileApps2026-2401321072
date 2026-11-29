package main

import (
	"bytes"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/broker"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/protocol"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestOperatorLifecycleAndConfigurationErrors(t *testing.T) {
	dir := t.TempDir()
	os.Chmod(dir, 0700)
	config := filepath.Join(dir, "config.json")
	var out, errOut bytes.Buffer
	if run([]string{"init", "--config", config}, &out, &errOut) != 0 {
		t.Fatal(errOut.String())
	}
	out.Reset()
	bundle := filepath.Join(dir, "private-bundle")
	if run([]string{"register", "--config", config, "--name", "Fixture", "--out", bundle}, &out, &errOut) != 0 {
		t.Fatal(errOut.String())
	}
	parts := strings.Fields(out.String())
	route := parts[2]
	if len(route) != 22 {
		t.Fatal("route metadata")
	}
	if run([]string{"revoke", "--config", config, "--route", route}, &out, &errOut) != 0 {
		t.Fatal(errOut.String())
	}
	if run([]string{"register", "--config", config, "--name", "Fixture", "--out", bundle}, &out, &errOut) == 0 {
		t.Fatal("secret overwrite")
	}
	if run([]string{"serve", "--config", filepath.Join(dir, "missing")}, &out, &errOut) == 0 {
		t.Fatal("missing configuration")
	}
}

func TestOperatorInvitationLifecycleAndRedaction(t *testing.T) {
	dir := t.TempDir()
	os.Chmod(dir, 0700)
	path := filepath.Join(dir, "config.json")
	file := filepath.Join(dir, "invitation")
	var out, errOut bytes.Buffer
	if run([]string{"init", "--config", path}, &out, &errOut) != 0 {
		t.Fatal(errOut.String())
	}
	if run([]string{"invite", "--config", path, "--name", "PC"}, &out, &errOut) == 0 {
		t.Fatal("secret printed to redirected output")
	}
	if run([]string{"invite", "--config", path, "--name", "PC", "--out", file}, &out, &errOut) != 0 {
		t.Fatal(errOut.String())
	}
	raw, e := broker.ReadPrivate(file, 2048)
	if e != nil {
		t.Fatal(e)
	}
	i, e := protocol.ParseInvitation(strings.TrimSpace(string(raw)))
	if e != nil {
		t.Fatal(e)
	}
	if run([]string{"invitations", "list", "--config", path}, &out, &errOut) != 0 {
		t.Fatal(errOut.String())
	}
	if strings.Contains(out.String()+errOut.String(), i.Token) {
		t.Fatal("secret in diagnostics")
	}
	if run([]string{"invitations", "revoke", "--config", path, "--id", i.ID}, &out, &errOut) != 0 {
		t.Fatal(errOut.String())
	}
	for _, args := range [][]string{{"invite", "--config", path, "--name", "PC", "--ttl", "1s", "--out", filepath.Join(dir, "bad")}, {"invitations", "revoke", "--config", path, "--id", "bad"}, {"invitations", "revoke", "--config", path, "--id", i.ID}} {
		if run(args, &out, &errOut) == 0 {
			t.Fatal("invalid invite operation", args)
		}
	}
	if run([]string{"invite", "--help"}, &out, &errOut) != 0 {
		t.Fatal("help")
	}
}
