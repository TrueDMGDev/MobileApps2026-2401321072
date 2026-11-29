package api

import (
	"bytes"
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/provision"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/telemetry"
	"github.com/coder/websocket"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestEnrollmentHTTPSAndIndependentStreamRevocation(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	store := provision.Store{Dir: filepath.Join(t.TempDir(), "state")}
	legacy, e := store.Initialize(provision.Settings{Name: "Fixture", Listen: "127.0.0.1:8443"})
	if e != nil {
		t.Fatal(e)
	}
	cfg, _ := store.Load()
	hub := telemetry.NewHub(telemetry.Snapshot{Type: "telemetry", APIVersion: 1, Timestamp: time.Now(), GPUs: []telemetry.GPU{}})
	handler := New(ctx, store, hub, Info{ID: cfg.ID, APIVersion: 1})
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
	roots := x509.NewCertPool()
	roots.AppendCertsFromPEM(pem)
	client := &http.Client{Timeout: 3 * time.Second, Transport: &http.Transport{TLSClientConfig: &tls.Config{RootCAs: roots, MinVersion: tls.VersionTLS12}}}
	defer client.CloseIdleConnections()
	enroll := func(name string) (provision.Issued, provision.Pairing) {
		t.Helper()
		p, e := store.CreatePairing("https://127.0.0.1:8443", time.Now())
		if e != nil {
			t.Fatal(e)
		}
		b, _ := json.Marshal(provision.EnrollmentRequest{AgentID: p.AgentID, SessionID: p.SessionID, Secret: p.Secret, ClientName: name})
		r, _ := http.NewRequest("POST", server.URL+"/api/v1/enroll", bytes.NewReader(b))
		// OkHttp adds UTF-8 to String request bodies. Exercise the Android wire format.
		r.Header.Set("Content-Type", "application/json; charset=utf-8")
		res, e := client.Do(r)
		if e != nil {
			t.Fatal(e)
		}
		defer res.Body.Close()
		var c provision.Issued
		if res.StatusCode != 201 || json.NewDecoder(res.Body).Decode(&c) != nil {
			t.Fatal("enrollment failed", res.StatusCode)
		}
		return c, p
	}
	a, used := enroll("Android A")
	b, _ := enroll("Android B")
	// Lost-response/replay cannot issue another credential.
	body, _ := json.Marshal(provision.EnrollmentRequest{AgentID: used.AgentID, SessionID: used.SessionID, Secret: used.Secret, ClientName: "Replay"})
	res, e := client.Post(server.URL+"/api/v1/enroll", "application/json", bytes.NewReader(body))
	if e != nil {
		t.Fatal(e)
	}
	io.Copy(io.Discard, res.Body)
	res.Body.Close()
	if res.StatusCode != 409 {
		t.Fatal("replay succeeded")
	}
	dial := func(token string) *websocket.Conn {
		t.Helper()
		c, _, e := websocket.Dial(ctx, "wss"+strings.TrimPrefix(server.URL, "https")+"/api/v1/telemetry/stream", &websocket.DialOptions{HTTPClient: client, HTTPHeader: http.Header{"Authorization": []string{"Bearer " + token}}})
		if e != nil {
			t.Fatal(e)
		}
		return c
	}
	first, second := dial(a.Token), dial(b.Token)
	defer first.CloseNow()
	defer second.CloseNow()
	readCtx, stop := context.WithTimeout(ctx, 4*time.Second)
	defer stop()
	first.Read(readCtx)
	second.Read(readCtx)
	if e = store.RevokeClient(a.ClientID); e != nil {
		t.Fatal(e)
	}
	if _, _, e = first.Read(readCtx); websocket.CloseStatus(e) != websocket.StatusPolicyViolation {
		t.Fatal("revocation did not close idle stream promptly")
	}
	hub.Publish(hub.Latest())
	if _, _, e = second.Read(readCtx); e != nil {
		t.Fatal("other stream lost", e)
	}
	if !store.Authorized(b.Token) || !store.Authorized(legacy) || store.Authorized(a.Token) {
		t.Fatal("revocation isolation")
	}
}
func TestEnrollmentValidationAndRateLimit(t *testing.T) {
	store := provision.Store{Dir: filepath.Join(t.TempDir(), "state")}
	_, e := store.Initialize(provision.Settings{Name: "Fixture", Listen: "127.0.0.1:8443"})
	if e != nil {
		t.Fatal(e)
	}
	s := New(context.Background(), store, telemetry.NewHub(telemetry.Snapshot{}), Info{})
	cases := []struct {
		method, path, body string
		status             int
	}{{"GET", "/api/v1/enroll", "", 405}, {"POST", "/api/v1/enroll?secret=fixture", "{}", 400}, {"POST", "/api/v1/enroll", "{", 400}, {"POST", "/api/v1/enroll", strings.Repeat("x", 2100), 400}, {"POST", "/api/v1/enroll", "{\"unknown\":true}", 400}, {"POST", "/api/v1/enroll", "{} {}", 400}, {"POST", "/api/v1/enroll", `{"agentId":"invalid","sessionId":"fixture","secret":"fixture","clientName":"Fixture"}`, 409}, {"POST", "/api/v1/enroll", "{}", 429}}
	for _, tc := range cases {
		r := httptest.NewRequest(tc.method, tc.path, strings.NewReader(tc.body))
		r.Header.Set("Content-Type", "application/json")
		w := httptest.NewRecorder()
		s.ServeHTTP(w, r)
		if w.Code != tc.status {
			t.Fatalf("%s status %d expected %d", tc.path, w.Code, tc.status)
		}
	}
}

func TestEnrollmentDecoderRejectsDuplicateFieldsAndTypes(t *testing.T) {
	for _, body := range []string{`{"agentId":"a","agentId":"b","sessionId":"s","secret":"x","clientName":"C"}`, `{"agentId":"a","sessionId":"s","secret":42,"clientName":"C"}`, `{"agentId":"a","sessionId":"s","clientName":"C"}`, `[]`, `null`} {
		if _, ok := decodeEnrollment(strings.NewReader(body)); ok {
			t.Fatal("malformed enrollment accepted")
		}
	}
}

func TestEnrollmentRejectsUnsupportedMediaTypes(t *testing.T) {
	for _, contentType := range []string{"text/plain", "application/json; charset=iso-8859-1", "application/json; boundary=fixture", "application/json; charset=utf-8; extra=value", "application/json; charset"} {
		s := New(context.Background(), provision.Store{}, telemetry.NewHub(telemetry.Snapshot{}), Info{})
		r := httptest.NewRequest("POST", "/api/v1/enroll", strings.NewReader("{}"))
		r.Header.Set("Content-Type", contentType)
		w := httptest.NewRecorder()
		s.ServeHTTP(w, r)
		if w.Code != 400 {
			t.Fatalf("unsupported media type accepted: %s (%d)", contentType, w.Code)
		}
	}
}
