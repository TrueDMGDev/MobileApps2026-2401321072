package api

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/provision"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/telemetry"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/broker"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/connector"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/enrollment"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/protocol"
	"github.com/coder/websocket"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestRelayAndAgentRestartRevocationRecoveryWithAuthenticatedTelemetry(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 35*time.Second)
	defer cancel()
	wait := func(label string, fn func() bool) {
		t.Helper()
		deadline := time.Now().Add(5 * time.Second)
		for !fn() {
			if time.Now().After(deadline) {
				t.Fatal(label)
			}
			time.Sleep(20 * time.Millisecond)
		}
	}
	apiListener, e := net.Listen("tcp", "127.0.0.1:0")
	if e != nil {
		t.Fatal(e)
	}
	destination := apiListener.Addr().String()
	store := provision.Store{Dir: filepath.Join(t.TempDir(), "agent")}
	if e = store.SetupLocal(provision.Settings{Name: "Isolated recovery agent", Listen: destination}); e != nil {
		t.Fatal(e)
	}
	settings, _ := store.Load()
	certFile, keyFile, _ := store.TLSFiles()
	pair, e := tls.LoadX509KeyPair(certFile, keyFile)
	if e != nil {
		t.Fatal(e)
	}
	cert, e := x509.ParseCertificate(pair.Certificate[0])
	if e != nil {
		t.Fatal(e)
	}
	roots := x509.NewCertPool()
	roots.AddCert(cert)
	var apiServer *httptest.Server
	var stopAPI context.CancelFunc
	bootAPI := func(ln net.Listener) {
		apiCtx, end := context.WithCancel(ctx)
		stopAPI = end
		cpu := 37.0
		hub := telemetry.NewHub(telemetry.Snapshot{Type: "telemetry", APIVersion: 1, Timestamp: time.Now(), CPUUsagePercent: &cpu, GPUs: []telemetry.GPU{}})
		apiServer = httptest.NewUnstartedServer(New(apiCtx, store, hub, Info{ID: settings.ID, Name: settings.Name, APIVersion: 1, Capabilities: []string{"telemetry", "telemetry.stream"}}))
		apiServer.Listener.Close()
		apiServer.Listener = ln
		apiServer.TLS = &tls.Config{Certificates: []tls.Certificate{pair}, MinVersion: tls.VersionTLS12}
		apiServer.StartTLS()
	}
	bootAPI(apiListener)
	defer func() { stopAPI(); apiServer.Close() }()
	dir := t.TempDir()
	os.Chmod(dir, 0700)
	cfg := broker.Default(dir)
	outer := httptest.NewUnstartedServer(nil)
	cfg.PublicURL = "https://" + outer.Listener.Addr().String()
	if e = broker.Initialize(cfg); e != nil {
		t.Fatal(e)
	}
	b, e := broker.New(ctx, cfg)
	if e != nil {
		t.Fatal(e)
	}
	outer.Config.Handler = b
	outer.StartTLS()
	defer func() { b.Close(); outer.Close() }()
	outerTLS := outer.TLS.Clone()
	outerClient := outer.Client()
	defer outerClient.CloseIdleConnections()
	invite, e := broker.Invite(cfg, "Isolated recovery", time.Minute, time.Now())
	if e != nil {
		t.Fatal(e)
	}
	reg, e := enrollment.Redeem(ctx, invite, protocol.Random(32), outerClient)
	if e != nil {
		t.Fatal(e)
	}
	var stopConnector context.CancelFunc
	var connectorDone chan error
	startConnector := func() {
		connectorCtx, end := context.WithCancel(ctx)
		stopConnector = end
		connectorDone = make(chan error, 1)
		registration := reg
		go func() {
			connectorDone <- (connector.Connector{Registration: registration, Destination: destination, Allowed: settings.Addresses(), Client: outerClient}).Run(connectorCtx)
		}()
	}
	startConnector()
	stopCurrent := func() {
		if connectorDone != nil {
			stopConnector()
			<-connectorDone
			connectorDone = nil
		}
	}
	defer stopCurrent()
	wait("initial outbound control", func() bool { return b.Stats().Agents == 1 })
	p, e := store.CreatePairing("", time.Now())
	if e != nil {
		t.Fatal(e)
	}
	one, e := store.Enroll(provision.EnrollmentRequest{AgentID: p.AgentID, SessionID: p.SessionID, Secret: p.Secret, ClientName: "One"}, time.Now())
	if e != nil {
		t.Fatal(e)
	}
	p, e = store.CreatePairing("", time.Now())
	if e != nil {
		t.Fatal(e)
	}
	two, e := store.Enroll(provision.EnrollmentRequest{AgentID: p.AgentID, SessionID: p.SessionID, Secret: p.Secret, ClientName: "Two"}, time.Now())
	if e != nil {
		t.Fatal(e)
	}
	tunnelTransport := &http.Transport{DialTLSContext: func(c context.Context, _, _ string) (net.Conn, error) {
		ws, _, err := websocket.Dial(c, protocol.WS(reg.URL, protocol.ClientPath(reg.Route)), &websocket.DialOptions{HTTPClient: outerClient, HTTPHeader: http.Header{"Authorization": []string{"Bearer " + reg.Admission}}})
		if err != nil {
			return nil, err
		}
		raw := websocket.NetConn(ctx, ws, websocket.MessageBinary)
		ws.SetReadLimit(protocol.MaxMessage)
		inner := tls.Client(raw, &tls.Config{RootCAs: roots, ServerName: "127.0.0.1", MinVersion: tls.VersionTLS12})
		if err = inner.HandshakeContext(c); err != nil {
			inner.Close()
			return nil, err
		}
		return inner, nil
	}}
	defer tunnelTransport.CloseIdleConnections()
	tunneled := &http.Client{Transport: tunnelTransport, Timeout: 2 * time.Second}
	direct := &http.Client{Transport: &http.Transport{TLSClientConfig: &tls.Config{RootCAs: roots, MinVersion: tls.VersionTLS12}}, Timeout: 2 * time.Second}
	defer direct.CloseIdleConnections()
	request := func(client *http.Client, token string, path string) int {
		q, _ := http.NewRequestWithContext(ctx, "GET", apiServer.URL+path, nil)
		q.Header.Set("Authorization", "Bearer "+token)
		response, err := client.Do(q)
		if err != nil {
			return 0
		}
		defer response.Body.Close()
		if path == "/api/v1/telemetry" && response.StatusCode == 200 {
			var sample telemetry.Snapshot
			if json.NewDecoder(response.Body).Decode(&sample) != nil || sample.CPUUsagePercent == nil || *sample.CPUUsagePercent != 37 || sample.Timestamp.IsZero() {
				t.Fatal("authenticated telemetry content")
			}
		}
		return response.StatusCode
	}
	if request(tunneled, one.Token, "/api/v1/telemetry") != 200 {
		t.Fatal("initial authenticated relay telemetry")
	}
	ws, _, e := websocket.Dial(ctx, "wss"+strings.TrimPrefix(apiServer.URL, "https")+"/api/v1/telemetry/stream", &websocket.DialOptions{HTTPClient: tunneled, HTTPHeader: http.Header{"Authorization": []string{"Bearer " + one.Token}}})
	if e != nil {
		t.Fatal(e)
	}
	defer ws.CloseNow()
	if _, _, e = ws.Read(ctx); e != nil {
		t.Fatal(e)
	}
	// Restart the real broker handler AND HTTPS listener, retaining only disk
	// registry, public origin and TLS identity. Existing sessions must terminate.
	address := outer.Listener.Addr().String()
	b.Close()
	outer.Close()
	readCtx, end := context.WithTimeout(ctx, time.Second)
	_, _, e = ws.Read(readCtx)
	end()
	if e == nil {
		t.Fatal("interrupted telemetry survived relay restart")
	}
	ln, e := net.Listen("tcp", address)
	if e != nil {
		t.Fatal(e)
	}
	b, e = broker.New(ctx, cfg)
	if e != nil {
		t.Fatal(e)
	}
	outer = httptest.NewUnstartedServer(b)
	outer.Listener.Close()
	outer.Listener = ln
	outer.TLS = outerTLS
	outer.StartTLS()
	wait("outbound control reconnect after relay restart", func() bool { return b.Stats().Agents == 1 })
	tunnelTransport.CloseIdleConnections()
	if request(tunneled, one.Token, "/api/v1/telemetry") != 200 {
		t.Fatal("relay restart did not recover authenticated telemetry")
	}
	// Restart the API/agent side with the original state and certificate.
	stopAPI()
	apiServer.Close()
	ln, e = net.Listen("tcp", destination)
	if e != nil {
		t.Fatal(e)
	}
	bootAPI(ln)
	tunnelTransport.CloseIdleConnections()
	direct.CloseIdleConnections()
	if request(tunneled, one.Token, "/api/v1/telemetry") != 200 {
		t.Fatal("agent API restart lost trust/client")
	}
	// An outbound connector process interruption is independently recoverable.
	stopCurrent()
	wait("old control cleanup", func() bool { return b.Stats().Agents == 0 })
	startConnector()
	wait("agent connector restart", func() bool { return b.Stats().Agents == 1 })
	tunnelTransport.CloseIdleConnections()
	if request(tunneled, two.Token, "/api/v1/telemetry") != 200 {
		t.Fatal("connector restart")
	}
	if e = store.RevokeClient(one.ClientID); e != nil {
		t.Fatal(e)
	}
	if request(tunneled, one.Token, "/api/v1/info") != 401 || request(tunneled, two.Token, "/api/v1/telemetry") != 200 {
		t.Fatal("independent client revocation isolation")
	}
	if e = broker.Revoke(cfg, reg.Route); e != nil {
		t.Fatal(e)
	}
	wait("registration revocation", func() bool { return b.Stats().Agents == 0 })
	tunnelTransport.CloseIdleConnections()
	if request(tunneled, two.Token, "/api/v1/info") == 200 {
		t.Fatal("revoked route accepted")
	}
	if request(direct, two.Token, "/api/v1/telemetry") != 200 {
		t.Fatal("relay failure broke direct LAN")
	}
	stopCurrent()
	invite, e = broker.Invite(cfg, "Restored isolated route", time.Minute, time.Now())
	if e != nil {
		t.Fatal(e)
	}
	reg, e = enrollment.Redeem(ctx, invite, protocol.Random(32), outerClient)
	if e != nil {
		t.Fatal(e)
	}
	startConnector()
	wait("restored registration", func() bool { return b.Stats().Agents == 1 })
	tunnelTransport.CloseIdleConnections()
	if request(tunneled, two.Token, "/api/v1/telemetry") != 200 {
		t.Fatal("valid connectivity did not recover")
	}
	current, _ := store.Load()
	if current.ID != settings.ID {
		t.Fatal("identity changed")
	}
}
