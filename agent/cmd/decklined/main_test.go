package main

import (
	"bytes"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestRun(t *testing.T) {
	tests := []struct {
		name        string
		args        []string
		code        int
		output      string
		errorOutput string
	}{
		{"no args", nil, 0, "Authenticated telemetry, actions, media and audio with explicit local client grants", ""},
		{"help", []string{"--help"}, 0, "", "Usage: decklined"},
		{"short help", []string{"-h"}, 0, "", "Usage: decklined"},
		{"version", []string{"--version"}, 0, "decklined 0.7.0", ""},
		{"default validation", []string{"--check-config"}, 0, "Configuration valid. No listener started.", ""},
		{"custom validation", []string{"--check-config", "--name", "My PC", "--listen", "[::1]:8765"}, 0, "Configuration valid.", ""},
		{"wildcard", []string{"--check-config", "--listen", "0.0.0.0:8765"}, 2, "", "invalid configuration"},
		{"invalid name", []string{"--check-config", "--name", ""}, 2, "", "invalid configuration"},
		{"unknown flag", []string{"--token", "secret"}, 2, "", "flag provided but not defined"},
		{"missing value", []string{"--listen"}, 2, "", "flag needs an argument"},
		{"positional", []string{"start"}, 2, "", "unexpected positional"},
		{"trailing argument", []string{"--check-config", "start"}, 2, "", "unexpected positional"},
		{"conflicting modes", []string{"--version", "--check-config"}, 2, "", "cannot be combined"},
		{"version with config", []string{"--version", "--name", "PC"}, 2, "", "cannot be combined"},
		{"options without check", []string{"--name", "PC"}, 2, "", "use --check-config"},
		{"false version", []string{"--version=false"}, 2, "", "use --check-config"},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			var stdout, stderr bytes.Buffer
			if code := run(test.args, &stdout, &stderr); code != test.code {
				t.Fatalf("exit = %d, want %d; stderr: %s", code, test.code, &stderr)
			}
			if !strings.Contains(stdout.String(), test.output) || !strings.Contains(stderr.String(), test.errorOutput) {
				t.Fatalf("unexpected output: stdout=%q stderr=%q", &stdout, &stderr)
			}
			if test.code != 0 && stdout.Len() != 0 {
				t.Fatalf("failure printed success output: %s", &stdout)
			}
		})
	}
}

func TestLegacySecretsAreRedactedUnlessExplicitlyAuthorized(t *testing.T) {
	var out, errOut bytes.Buffer
	dir := filepath.Join(t.TempDir(), "state")
	if code := run([]string{"init", "--state-dir", dir}, &out, &errOut); code != 0 {
		t.Fatal(errOut.String())
	}
	hash, e := os.ReadFile(filepath.Join(dir, "token.sha256"))
	if e != nil || string(hash) != "revoked" {
		t.Fatal("default init left shared access enabled")
	}
	if code := run([]string{"rotate-token", "--state-dir", dir}, &out, &errOut); code == 0 {
		t.Fatal("implicit legacy rotation")
	}
	if code := run([]string{"rotate-token", "--state-dir", dir, "--show-legacy-token"}, &out, &errOut); code == 0 {
		t.Fatal("legacy secret redirected")
	}
	after, _ := os.ReadFile(filepath.Join(dir, "token.sha256"))
	if !bytes.Equal(hash, after) {
		t.Fatal("rejected display mutated credential")
	}
}
