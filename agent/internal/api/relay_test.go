package api

import (
	"bytes"
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/actions"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/provision"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/telemetry"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/broker"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/connector"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/enrollment"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/protocol"
	"github.com/coder/websocket"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func TestRealAPIEnrollmentTelemetryAndRevocationThroughRelay(t *testing.T) {
	t.Run("manual registration compatibility", func(t *testing.T) { testRealAPIRelay(t, false) })
	t.Run("invitation onboarding", func(t *testing.T) { testRealAPIRelay(t, true) })
}
func testRealAPIRelay(t *testing.T, invite bool) {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	state := filepath.Join(t.TempDir(), "agent")
	store := provision.Store{Dir: state}
	apiServer := httptest.NewUnstartedServer(http.NotFoundHandler())
	defer apiServer.Close()
	destination := apiServer.Listener.Addr().String()
	legacy, e := store.Initialize(provision.Settings{Name: "Relayed agent", Listen: destination})
	if e != nil {
		t.Fatal(e)
	}
	settings, _ := store.Load()
	hub := telemetry.NewHub(telemetry.Snapshot{Type: "telemetry", APIVersion: 1, Timestamp: time.Now(), GPUs: []telemetry.GPU{}})
	handler := New(ctx, store, hub, Info{ID: settings.ID, Name: settings.Name, APIVersion: 1})
	manager, err := actions.New(ctx, actions.Store{Dir: state}, actions.Linux{}, store.ClientActive)
	if err != nil {
		t.Fatal(err)
	}
	defer manager.Close()
	handler.Actions = manager
	handler.Controls = controlFixture(t, store)
	apiServer.Config.Handler = handler
	cert, key, _ := store.TLSFiles()
	pair, e := tls.LoadX509KeyPair(cert, key)
	if e != nil {
		t.Fatal(e)
	}
	apiServer.TLS = &tls.Config{Certificates: []tls.Certificate{pair}, MinVersion: tls.VersionTLS12}
	apiServer.StartTLS()
	pem, _ := os.ReadFile(cert)
	roots := x509.NewCertPool()
	roots.AppendCertsFromPEM(pem)
	dir := t.TempDir()
	os.Chmod(dir, 0700)
	cfg := broker.Default(dir)
	outer := httptest.NewUnstartedServer(nil)
	cfg.PublicURL = "https://" + outer.Listener.Addr().String()
	broker.Initialize(cfg)
	b, e := broker.New(ctx, cfg)
	if e != nil {
		t.Fatal(e)
	}
	defer b.Close()
	outer.Config.Handler = b
	outer.StartTLS()
	defer outer.Close()
	cfg.PublicURL = outer.URL
	bundle := filepath.Join(dir, "registration")
	var reg protocol.Registration
	before, _ := os.ReadFile(filepath.Join(state, "agent.json"))
	if invite {
		i, err := broker.Invite(cfg, "Agent", 5*time.Minute, time.Now())
		if err != nil {
			t.Fatal(err)
		}
		reg, e = enrollment.Redeem(ctx, i, protocol.Random(32), outer.Client())
		if e != nil {
			t.Fatal(e)
		}
		e = store.Mutate(func() error { return store.SaveRelay(reg, destination) })
	} else {
		if _, e = broker.Register(cfg, "Agent", bundle); e != nil {
			t.Fatal(e)
		}
		raw, _ := os.ReadFile(bundle)
		json.Unmarshal(raw, &reg)
		e = store.ConfigureRelay(bundle, destination)
	}
	if e != nil {
		t.Fatal(e)
	}
	after, _ := os.ReadFile(filepath.Join(state, "agent.json"))
	if !bytes.Equal(before, after) || !store.Authorized(legacy) {
		t.Fatal("provisioning changed")
	}
	p, e := store.CreatePairing(apiServer.URL, time.Now())
	if e != nil {
		t.Fatal(e)
	}
	p, e = store.RelayPairing(p, false)
	if e != nil || p.Version != 2 || p.Relay.Admission != reg.Admission {
		t.Fatal("relay QR")
	}
	compact, e := provision.EncodePairing(p)
	if e != nil || !strings.HasPrefix(compact, "DLP2:") || len(compact) > 4096 {
		t.Fatal("compact QR")
	}
	connectorCtx, stopConnector := context.WithCancel(ctx)
	done := make(chan error, 1)
	go func() {
		done <- (connector.Connector{Registration: reg, Destination: destination, Allowed: settings.Addresses(), Client: outer.Client()}).Run(connectorCtx)
	}()
	defer func() { stopConnector(); <-done }()
	deadline := time.Now().Add(3 * time.Second)
	for b.Stats().Agents != 1 && time.Now().Before(deadline) {
		time.Sleep(10 * time.Millisecond)
	}
	if b.Stats().Agents != 1 {
		t.Fatal("outbound registration")
	}
	var tunnels atomic.Int64
	transport := &http.Transport{DialTLSContext: func(dialCtx context.Context, network, address string) (net.Conn, error) {
		tunnels.Add(1)
		ws, _, e := websocket.Dial(dialCtx, protocol.WS(reg.URL, protocol.ClientPath(reg.Route)), &websocket.DialOptions{HTTPClient: outer.Client(), HTTPHeader: http.Header{"Authorization": []string{"Bearer " + reg.Admission}}, CompressionMode: websocket.CompressionDisabled})
		if e != nil {
			return nil, e
		}
		raw := websocket.NetConn(ctx, ws, websocket.MessageBinary)
		ws.SetReadLimit(protocol.MaxMessage)
		inner := tls.Client(raw, &tls.Config{ServerName: "127.0.0.1", RootCAs: roots, MinVersion: tls.VersionTLS12})
		if e = inner.HandshakeContext(dialCtx); e != nil {
			inner.Close()
			return nil, e
		}
		return inner, nil
	}}
	defer transport.CloseIdleConnections()
	client := &http.Client{Transport: transport, Timeout: 4 * time.Second}
	request, _ := json.Marshal(provision.EnrollmentRequest{AgentID: p.AgentID, SessionID: p.SessionID, Secret: p.Secret, ClientName: "Relay Android fixture"})
	res, e := client.Post(apiServer.URL+"/api/v1/enroll", "application/json", bytes.NewReader(request))
	if e != nil {
		t.Fatal(e)
	}
	var issued provision.Issued
	json.NewDecoder(res.Body).Decode(&issued)
	res.Body.Close()
	if res.StatusCode != 201 || issued.AgentID != settings.ID || !store.Authorized(issued.Token) {
		t.Fatal("inner enrollment failed")
	}
	req, _ := http.NewRequestWithContext(ctx, "GET", apiServer.URL+"/api/v1/info", nil)
	req.Header.Set("Authorization", "Bearer "+issued.Token)
	res, e = client.Do(req)
	if e != nil {
		t.Fatal(e)
	}
	res.Body.Close()
	if res.StatusCode != 200 {
		t.Fatal("inner REST")
	}
	verifyActionAcrossTransports(t, ctx, store, handler, apiServer.URL, roots, client, issued, legacy)
	verifyControlsAcrossTransports(t, ctx, store, handler, apiServer.URL, roots, client, issued, legacy)

	ws, _, e := websocket.Dial(ctx, "wss"+strings.TrimPrefix(apiServer.URL, "https")+"/api/v1/telemetry/stream", &websocket.DialOptions{HTTPClient: client, HTTPHeader: http.Header{"Authorization": []string{"Bearer " + issued.Token}}})
	if e != nil {
		t.Fatal(e)
	}
	defer ws.CloseNow()
	if _, data, e := ws.Read(ctx); e != nil || !bytes.Contains(data, []byte("telemetry")) {
		t.Fatal("inner WSS", e)
	}
	if e = store.RevokeClient(issued.ClientID); e != nil {
		t.Fatal(e)
	}
	if _, _, e = ws.Read(ctx); websocket.CloseStatus(e) != websocket.StatusPolicyViolation {
		t.Fatal("inner revocation", e)
	}
	if tunnels.Load() < 2 || b.Stats().ForwardedBytes == 0 {
		t.Fatal("actual relay not exercised")
	}
	// Stopping the optional connector cannot take down the local API or rotate credentials.
	stopConnector()
	direct := &http.Client{Transport: &http.Transport{TLSClientConfig: &tls.Config{RootCAs: roots, MinVersion: tls.VersionTLS12}}, Timeout: time.Second}
	defer direct.CloseIdleConnections()
	req, _ = http.NewRequest("GET", apiServer.URL+"/api/v1/info", nil)
	req.Header.Set("Authorization", "Bearer "+legacy)
	res, e = direct.Do(req)
	if e != nil {
		t.Fatal(e)
	}
	io.Copy(io.Discard, res.Body)
	res.Body.Close()
	if res.StatusCode != 200 {
		t.Fatal("direct API affected by relay failure")
	}
}
