package api

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/provision"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/telemetry"
	"github.com/coder/websocket"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestActualTLSAuthenticationAndStreams(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	store := provision.Store{Dir: filepath.Join(t.TempDir(), "state")}
	token, e := store.Initialize(provision.Settings{Name: "TLS fixture", Listen: "127.0.0.1:8443"})
	if e != nil {
		t.Fatal(e)
	}
	h := telemetry.NewHub(telemetry.Snapshot{Type: "telemetry", APIVersion: 1, Timestamp: time.Now(), GPUs: []telemetry.GPU{}})
	handler := New(ctx, store, h, Info{ID: "fixture", APIVersion: 1})
	server := httptest.NewUnstartedServer(handler)
	cert, key, _ := store.TLSFiles()
	pair, e := tls.LoadX509KeyPair(cert, key)
	if e != nil {
		t.Fatal(e)
	}
	server.TLS = &tls.Config{Certificates: []tls.Certificate{pair}, MinVersion: tls.VersionTLS12}
	server.StartTLS()
	defer server.Close()
	pem, _ := os.ReadFile(cert)
	pool := x509.NewCertPool()
	pool.AppendCertsFromPEM(pem)
	client := &http.Client{Transport: &http.Transport{TLSClientConfig: &tls.Config{RootCAs: pool, MinVersion: tls.VersionTLS12}}, Timeout: 3 * time.Second}
	if _, e := http.Get(server.URL + "/api/v1/info"); e == nil {
		t.Fatal("unknown TLS identity accepted")
	}
	request := func(path, method, bearer string) int {
		t.Helper()
		r, _ := http.NewRequest(method, server.URL+path, nil)
		if bearer != "" {
			r.Header.Set("Authorization", "Bearer "+bearer)
		}
		res, e := client.Do(r)
		if e != nil {
			t.Fatal(e)
		}
		defer res.Body.Close()
		return res.StatusCode
	}
	if request("/api/v1/info", "GET", "") != 401 || request("/api/v1/telemetry", "GET", token) != 200 || request("/api/v2/info", "GET", token) != 404 || request("/api/v1/info", "POST", token) != 405 || request("/api/v1/info?token=forbidden", "GET", token) != 400 {
		t.Fatal("API errors")
	}
	wsURL := "wss" + strings.TrimPrefix(server.URL, "https") + "/api/v1/telemetry/stream"
	if c, res, e := websocket.Dial(ctx, wsURL, &websocket.DialOptions{HTTPClient: client}); e == nil || res.StatusCode != 401 {
		if c != nil {
			c.CloseNow()
		}
		t.Fatal("unauthorized upgrade")
	}
	header := http.Header{"Authorization": []string{"Bearer " + token}}
	stream, _, e := websocket.Dial(ctx, wsURL, &websocket.DialOptions{HTTPClient: client, HTTPHeader: header})
	if e != nil {
		t.Fatal(e)
	}
	defer stream.CloseNow()
	readCtx, stop := context.WithTimeout(ctx, 3*time.Second)
	defer stop()
	_, data, e := stream.Read(readCtx)
	if e != nil {
		t.Fatal(e)
	}
	var s telemetry.Snapshot
	if json.Unmarshal(data, &s) != nil || s.APIVersion != 1 {
		t.Fatal("stream schema")
	}
	next, e := store.Rotate()
	if e != nil {
		t.Fatal(e)
	}
	if request("/api/v1/info", "GET", token) != 401 || request("/api/v1/info", "GET", next) != 200 {
		t.Fatal("rotation")
	}
	h.Publish(h.Latest())
	if _, _, e := stream.Read(readCtx); websocket.CloseStatus(e) != websocket.StatusPolicyViolation {
		t.Fatal("active stream not revoked", e)
	}
	second, _, e := websocket.Dial(ctx, wsURL, &websocket.DialOptions{HTTPClient: client, HTTPHeader: http.Header{"Authorization": []string{"Bearer " + next}}})
	if e != nil {
		t.Fatal(e)
	}
	defer second.CloseNow()
	// An unsupported application message is rejected; this is a server-to-client-only protocol.
	if e := second.Write(ctx, websocket.MessageText, []byte("unexpected")); e != nil {
		t.Fatal(e)
	}
	_, _, _ = second.Read(readCtx)
	if _, _, e := second.Read(readCtx); e == nil {
		t.Fatal("client message accepted")
	}
	slow, _, e := websocket.Dial(ctx, wsURL, &websocket.DialOptions{HTTPClient: client, HTTPHeader: http.Header{"Authorization": []string{"Bearer " + next}}})
	if e != nil {
		t.Fatal(e)
	}
	for i := 0; i < 1000; i++ {
		h.Publish(h.Latest())
	}
	slow.CloseNow()
	cancel()
	done := make(chan struct{})
	go func() { handler.wg.Wait(); close(done) }()
	select {
	case <-done:
	case <-time.After(5 * time.Second):
		t.Fatal("shutdown blocked")
	}
	if e := store.Revoke(); e != nil || store.Authorized(next) {
		t.Fatal("revoke")
	}
}

func TestRequestValidationAndAuthBudget(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	store := provision.Store{Dir: filepath.Join(t.TempDir(), "state")}
	token, e := store.Initialize(provision.Settings{Name: "Fixture", Listen: "127.0.0.1:8443"})
	if e != nil {
		t.Fatal(e)
	}
	s := New(ctx, store, telemetry.NewHub(telemetry.Snapshot{}), Info{})
	cases := []struct {
		path, method, body, origin string
		status                     int
	}{
		{"/api/v1/info", "GET", "", "https://browser.invalid", 403},
		{"/api/v1/info", "GET", "unexpected", "", 400},
		{"/api/v1/info", "GET", strings.Repeat("x", 5000), "", 400},
		{"/unimplemented", "GET", "", "", 404},
	}
	for _, tc := range cases {
		r := httptest.NewRequest(tc.method, tc.path, strings.NewReader(tc.body))
		r.Header.Set("Authorization", "Bearer "+token)
		r.Header.Set("Origin", tc.origin)
		w := httptest.NewRecorder()
		s.ServeHTTP(w, r)
		if w.Code != tc.status {
			t.Fatal(tc, w.Code)
		}
	}
	for i := 0; i < 6; i++ {
		r := httptest.NewRequest("GET", "/api/v1/info", nil)
		w := httptest.NewRecorder()
		s.ServeHTTP(w, r)
		expected := 401
		if i == 5 {
			expected = 429
		}
		if w.Code != expected {
			t.Fatal("auth rate budget", w.Code)
		}
	}
}
