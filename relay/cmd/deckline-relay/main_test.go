package main

import (
	"bytes"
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
