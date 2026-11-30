package api

import (
	"bytes"
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/actions"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/provision"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

// Invoked by both existing real broker/connector integration cases. The only
// process launched is a synthetic script writing a marker in an isolated directory.
func verifyActionAcrossTransports(t *testing.T, ctx context.Context, store provision.Store, handler *Server, base string, roots *x509.CertPool, relay *http.Client, issued provision.Issued, legacy string) {
	t.Helper()
	dir := t.TempDir()
	marker := filepath.Join(dir, "marker")
	exe := filepath.Join(dir, "fixture")
	if e := os.WriteFile(exe, []byte("#!/bin/sh\nprintf 'executed\\n' >> \"$1\"\nsleep 0.2\n"), 0700); e != nil {
		t.Fatal(e)
	}
	registry := actions.Store{Dir: store.Dir}
	d := actions.Definition{ID: "fixture.action", Name: "Marker", Description: "Harmless isolated fixture", Type: "command", Enabled: true, TimeoutSeconds: 3, Executable: exe, Arguments: []string{marker}}
	if e := registry.Put(d, false); e != nil {
		t.Fatal(e)
	}
	direct := &http.Client{Transport: &http.Transport{TLSClientConfig: &tls.Config{RootCAs: roots, MinVersion: tls.VersionTLS12}}, Timeout: 4 * time.Second}
	defer direct.CloseIdleConnections()
	request := func(client *http.Client, token, method, path, body string) (int, []byte) {
		q, _ := http.NewRequestWithContext(ctx, method, base+"/api/v1/"+path, strings.NewReader(body))
		q.Header.Set("Authorization", "Bearer "+token)
		if method == "POST" {
			q.Header.Set("Content-Type", "application/json")
		}
		r, e := client.Do(q)
		if e != nil {
			t.Fatal(e)
		}
		defer r.Body.Close()
		b, e := io.ReadAll(io.LimitReader(r.Body, 65537))
		if e != nil || len(b) > 65536 {
			t.Fatal("bounded API response")
		}
		return r.StatusCode, b
	}
	payload := `{"requestId":"00000000-0000-0000-0000-000000000001"}`
	for _, token := range []string{issued.Token, legacy} {
		if code, _ := request(relay, token, "POST", "actions/fixture.action/execute", payload); code != 403 {
			t.Fatal("telemetry-only privilege escalation", code)
		}
	}
	if e := registry.Grant(issued.ClientID, d.ID, true); e != nil {
		t.Fatal(e)
	}
	p, _ := store.CreatePairing("", time.Now())
	other, e := store.Enroll(provision.EnrollmentRequest{AgentID: p.AgentID, SessionID: p.SessionID, Secret: p.Secret, ClientName: "Unprivileged fixture"}, time.Now())
	if e != nil {
		t.Fatal(e)
	}
	if code, _ := request(direct, other.Token, "POST", "actions/fixture.action/execute", payload); code != 403 {
		t.Fatal("independent permission isolation")
	}
	if code, b := request(relay, issued.Token, "GET", "actions", ""); code != 200 || bytes.Contains(b, []byte(exe)) || bytes.Contains(b, []byte(marker)) || bytes.Contains(b, []byte("arguments")) {
		t.Fatal("discovery leaked local configuration", code)
	}
	for _, body := range []string{`{"requestId":"00000000-0000-0000-0000-000000000001","command":"touch bad"}`, `{"requestId":"00000000-0000-0000-0000-000000000001","arguments":["evil"]}`, `{"requestId":"bad"}`, `{"requestId":"x","requestId":"y"}`} {
		if code, _ := request(relay, issued.Token, "POST", "actions/fixture.action/execute", body); code != 400 {
			t.Fatal("remote execution definition accepted", code)
		}
	}
	code, b := request(direct, issued.Token, "POST", "actions/fixture.action/execute", payload)
	if code != 202 {
		t.Fatal("direct action rejected", code, string(b))
	}
	var one, two actions.Execution
	if json.Unmarshal(b, &one) != nil {
		t.Fatal("execution response")
	}
	// Repeat the same accepted request through a different transport immediately.
	code, b = request(relay, issued.Token, "POST", "actions/fixture.action/execute", payload)
	if code != 202 || json.Unmarshal(b, &two) != nil || two.ID != one.ID {
		t.Fatal("direct-to-relay retry lost idempotency", code)
	}
	if code, _ = request(relay, issued.Token, "GET", "telemetry", ""); code != 200 {
		t.Fatal("action blocked telemetry")
	}
	deadline := time.Now().Add(3 * time.Second)
	for {
		code, b = request(relay, issued.Token, "GET", "executions/"+one.ID, "")
		var result actions.Execution
		json.Unmarshal(b, &result)
		if code == 200 && result.State == "completed" {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("execution did not complete", string(b))
		}
		time.Sleep(15 * time.Millisecond)
	}
	contents, e := os.ReadFile(marker)
	if e != nil || string(contents) != "executed\n" {
		t.Fatal("actual marker missing or duplicated", e)
	}
	registry.Grant(issued.ClientID, d.ID, false)
	if code, _ = request(relay, issued.Token, "POST", "actions/fixture.action/execute", payload); code != 403 {
		t.Fatal("revoked permission accepted")
	}
	if code, _ = request(direct, issued.Token, "GET", "telemetry", ""); code != 200 {
		t.Fatal("action revocation revoked telemetry")
	}
	t.Log("Actual isolated marker executed once over direct TLS; duplicate through real relay did not repeat it; permissions, command rejection and telemetry passed")
}
