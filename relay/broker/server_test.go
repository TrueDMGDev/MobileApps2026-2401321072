package broker_test

import (
	"bytes"
	"context"
	"encoding/json"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/broker"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/connector"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/protocol"
	"github.com/coder/websocket"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
	"time"
)

type fixture struct {
	cfg broker.Config
	b   *broker.Server
	ts  *httptest.Server
	reg protocol.Registration
}

func setup(t *testing.T) *fixture {
	t.Helper()
	dir := t.TempDir()
	os.Chmod(dir, 0700)
	c := broker.Default(dir)
	c.PendingSeconds = 1
	c.MaxSessions = 2
	c.PerRoute = 2
	if e := broker.Initialize(c); e != nil {
		t.Fatal(e)
	}
	ctx, cancel := context.WithCancel(context.Background())
	b, e := broker.New(ctx, c)
	if e != nil {
		t.Fatal(e)
	}
	ts := httptest.NewTLSServer(b)
	c.PublicURL = ts.URL
	path := filepath.Join(dir, "bundle")
	if _, e = broker.Register(c, "fixture", path); e != nil {
		t.Fatal(e)
	}
	raw, _ := os.ReadFile(path)
	var reg protocol.Registration
	json.Unmarshal(raw, &reg)
	f := &fixture{c, b, ts, reg}
	t.Cleanup(func() { cancel(); b.Close(); ts.Close() })
	return f
}
func (f *fixture) dial(ctx context.Context, path, token string) (*websocket.Conn, int, error) {
	h := http.Header{"Authorization": []string{"Bearer " + token}}
	c, r, e := websocket.Dial(ctx, protocol.WS(f.ts.URL, path), &websocket.DialOptions{HTTPClient: f.ts.Client(), HTTPHeader: h, CompressionMode: websocket.CompressionDisabled})
	status := 0
	if r != nil {
		status = r.StatusCode
		if e != nil {
			r.Body.Close()
		}
	}
	return c, status, e
}
func wait(t *testing.T, p func() bool) {
	t.Helper()
	until := time.Now().Add(3 * time.Second)
	for time.Now().Before(until) {
		if p() {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatal("condition did not become true")
}
func TestRegistrationConfigAndStrictParsing(t *testing.T) {
	f := setup(t)
	bad := f.cfg
	bad.Listen = "0.0.0.0:0"
	if bad.Validate() == nil {
		t.Fatal("zero port")
	}
	bad = f.cfg
	bad.PublicURL = "https://x.invalid/?token=foo"
	if bad.Validate() == nil {
		t.Fatal("URL query")
	}
	bad = f.cfg
	bad.MaxSessions = 100000
	if bad.Validate() == nil {
		t.Fatal("unbounded limit")
	}
	b, _ := os.ReadFile(f.cfg.Registry)
	if bytes.Contains(b, []byte(f.reg.AgentToken)) || bytes.Contains(b, []byte(f.reg.Admission)) {
		t.Fatal("plaintext registry")
	}
	var o protocol.Open
	for _, v := range []string{`{"version":1,"version":1}`, `{"a":{"x":1,"x":2}}`, `{} {}`, `{"unexpected":1}`} {
		if protocol.StrictJSON([]byte(v), &o, 2048) == nil {
			t.Fatal(v)
		}
	}
	if _, e := broker.Register(f.cfg, "x", filepath.Join(filepath.Dir(f.cfg.Registry), "bundle")); e == nil {
		t.Fatal("overwrite bundle")
	}
	os.Chmod(f.cfg.Registry, 0644)
	if _, e := broker.LoadRegistry(f.cfg.Registry, 64); e == nil {
		t.Fatal("public registry accepted")
	}
	os.Chmod(f.cfg.Registry, 0600)
}
func TestAuthenticationRolesReplayExpiryAndRevocation(t *testing.T) {
	f := setup(t)
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	r := f.reg.Route
	for _, q := range [][2]string{{protocol.AgentPath(r), f.reg.Admission}, {protocol.ClientPath(r), f.reg.AgentToken}, {protocol.ClientPath(r), protocol.Random(32)}} {
		if _, status, e := f.dial(ctx, q[0], q[1]); e == nil || status != 403 {
			t.Fatalf("role auth %v %d", e, status)
		}
	}
	agent, _, e := f.dial(ctx, protocol.AgentPath(r), f.reg.AgentToken)
	if e != nil {
		t.Fatal(e)
	}
	defer agent.CloseNow()
	if _, status, e := f.dial(ctx, protocol.AgentPath(r), f.reg.AgentToken); e == nil || status != 409 {
		t.Fatal("duplicate accepted")
	}
	result := make(chan int, 1)
	go func() {
		c, status, _ := f.dial(ctx, protocol.ClientPath(r), f.reg.Admission)
		if c != nil {
			c.CloseNow()
		}
		result <- status
	}()
	_, raw, e := agent.Read(ctx)
	if e != nil {
		t.Fatal(e)
	}
	var o protocol.Open
	if protocol.StrictJSON(raw, &o, 2048) != nil || o.Validate() != nil {
		t.Fatal("open")
	}
	if _, status, e := f.dial(ctx, protocol.AttachPath(r, o.Session), f.reg.AgentToken); e == nil || status != 403 {
		t.Fatal("role-bound token")
	}
	if status := <-result; status != 504 {
		t.Fatalf("pending expiry %d", status)
	}
	if _, status, e := f.dial(ctx, protocol.AttachPath(r, o.Session), o.Token); e == nil || status != 403 {
		t.Fatal("expired attach")
	}
	go func() {
		c, status, _ := f.dial(ctx, protocol.ClientPath(r), f.reg.Admission)
		if c != nil {
			defer c.CloseNow()
			<-ctx.Done()
		}
		result <- status
	}()
	_, raw, e = agent.Read(ctx)
	if e != nil {
		t.Fatal(e)
	}
	json.Unmarshal(raw, &o)
	data, _, e := f.dial(ctx, protocol.AttachPath(r, o.Session), o.Token)
	if e != nil {
		t.Fatal(e)
	}
	defer data.CloseNow()
	if _, status, e := f.dial(ctx, protocol.AttachPath(r, o.Session), o.Token); e == nil || status != 403 {
		t.Fatal("replay attach")
	}
	if e = broker.Revoke(f.cfg, r); e != nil {
		t.Fatal(e)
	}
	wait(t, func() bool { return f.b.Stats().Sessions == 0 && f.b.Stats().Agents == 0 })
	if _, status, e := f.dial(ctx, protocol.ClientPath(r), f.reg.Admission); e == nil || status != 403 {
		t.Fatal("revoked registration")
	}
}
func TestConnectorBinaryIsolationLimitsAndCleanup(t *testing.T) {
	f := setup(t)
	ln, e := net.Listen("tcp", "127.0.0.1:0")
	if e != nil {
		t.Fatal(e)
	}
	defer ln.Close()
	go func() {
		for {
			c, e := ln.Accept()
			if e != nil {
				return
			}
			go func() { defer c.Close(); io.Copy(c, c) }()
		}
	}()
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	cfg := connector.Connector{Registration: f.reg, Destination: ln.Addr().String(), Allowed: []string{ln.Addr().String()}, Client: f.ts.Client()}
	bad := cfg
	bad.Destination = "127.0.0.1:1"
	if bad.Validate() == nil {
		t.Fatal("arbitrary forwarding")
	}
	done := make(chan error, 1)
	go func() { done <- cfg.Run(ctx) }()
	wait(t, func() bool { return f.b.Stats().Agents == 1 })
	var clients []*websocket.Conn
	for i := 0; i < 2; i++ {
		c, _, e := f.dial(ctx, protocol.ClientPath(f.reg.Route), f.reg.Admission)
		if e != nil {
			t.Fatal(e)
		}
		clients = append(clients, c)
		defer c.CloseNow()
		msg := bytes.Repeat([]byte{byte(i + 1)}, 16000)
		if e = c.Write(ctx, websocket.MessageBinary, msg); e != nil {
			t.Fatal(e)
		}
		typ, got, e := c.Read(ctx)
		if e != nil || typ != websocket.MessageBinary || !bytes.Equal(msg, got) {
			t.Fatalf("stream integrity %v", e)
		}
	}
	if _, status, e := f.dial(ctx, protocol.ClientPath(f.reg.Route), f.reg.Admission); e == nil || status != 429 {
		t.Fatal("session limit")
	}
	if f.b.Stats().ForwardedBytes != 64000 {
		t.Fatal(f.b.Stats())
	}
	w, e := clients[0].Writer(ctx, websocket.MessageBinary)
	if e != nil {
		t.Fatal(e)
	}
	_, _ = w.Write(make([]byte, protocol.MaxMessage+1))
	w.Close()
	readCtx, end := context.WithTimeout(ctx, 2*time.Second)
	defer end()
	if _, _, e = clients[0].Read(readCtx); e == nil {
		t.Fatal("oversized message accepted")
	}
	clients[1].CloseNow()
	wait(t, func() bool { return f.b.Stats().Sessions == 0 })
	cancel()
	if e = <-done; e != nil {
		t.Fatal(e)
	}
	wait(t, func() bool { return f.b.Stats().Agents == 0 })
}
func TestBearerSchemeIsRequiredBeforeSessionCreation(t *testing.T) {
	f := setup(t)
	r, e := http.NewRequest("GET", f.ts.URL+protocol.ClientPath(f.reg.Route), nil)
	if e != nil {
		t.Fatal(e)
	}
	r.Header.Set("Authorization", f.reg.Admission)
	response, e := f.ts.Client().Do(r)
	if e != nil {
		t.Fatal(e)
	}
	defer response.Body.Close()
	if response.StatusCode != 403 || f.b.Stats().Sessions != 0 {
		t.Fatal("malformed authorization accepted")
	}
}

func TestPublicTLSValidationAndRateBounds(t *testing.T) {
	f := setup(t)
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	h := http.Header{"Authorization": []string{"Bearer " + f.reg.Admission}}
	if c, _, e := websocket.Dial(ctx, protocol.WS(f.ts.URL, protocol.ClientPath(f.reg.Route)), &websocket.DialOptions{HTTPClient: &http.Client{}, HTTPHeader: h}); e == nil {
		c.CloseNow()
		t.Fatal("untrusted public certificate accepted")
	}
	for i := 0; i < f.cfg.RequestsPerMinute; i++ {
		f.dial(ctx, protocol.ClientPath(f.reg.Route), protocol.Random(32))
	}
	if _, status, e := f.dial(ctx, protocol.ClientPath(f.reg.Route), protocol.Random(32)); e == nil || status != 429 {
		t.Fatalf("rate limit %d", status)
	}
}

func TestBackpressureBandwidthAndUnrelatedClientProgress(t *testing.T) {
	f := setup(t)
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	control, _, e := f.dial(ctx, protocol.AgentPath(f.reg.Route), f.reg.AgentToken)
	if e != nil {
		t.Fatal(e)
	}
	defer control.CloseNow()
	// Attach an intentionally silent client and a second independent session.
	result := make(chan *websocket.Conn, 1)
	go func() { c, _, _ := f.dial(ctx, protocol.ClientPath(f.reg.Route), f.reg.Admission); result <- c }()
	_, raw, e := control.Read(ctx)
	if e != nil {
		t.Fatal(e)
	}
	var open protocol.Open
	json.Unmarshal(raw, &open)
	data, _, e := f.dial(ctx, protocol.AttachPath(f.reg.Route, open.Session), open.Token)
	if e != nil {
		t.Fatal(e)
	}
	defer data.CloseNow()
	silent := <-result
	if silent == nil {
		t.Fatal("silent client")
	}
	defer silent.CloseNow()
	producerDone := make(chan struct{})
	go func() {
		defer close(producerDone)
		for range 1024 {
			if data.Write(ctx, websocket.MessageBinary, make([]byte, protocol.MaxMessage)) != nil {
				return
			}
		}
	}()
	time.Sleep(200 * time.Millisecond)
	if f.b.Stats().ForwardedBytes > int64(f.cfg.BytesPerSecond/2+protocol.MaxMessage*2) {
		t.Fatal("bandwidth budget bypass")
	}
	go func() { c, _, _ := f.dial(ctx, protocol.ClientPath(f.reg.Route), f.reg.Admission); result <- c }()
	_, raw, e = control.Read(ctx)
	if e != nil {
		t.Fatal(e)
	}
	json.Unmarshal(raw, &open)
	second, _, e := f.dial(ctx, protocol.AttachPath(f.reg.Route, open.Session), open.Token)
	if e != nil {
		t.Fatal(e)
	}
	defer second.CloseNow()
	client := <-result
	if client == nil {
		t.Fatal("unrelated client")
	}
	defer client.CloseNow()
	if e = second.Write(ctx, websocket.MessageBinary, []byte("independent")); e != nil {
		t.Fatal(e)
	}
	short, end := context.WithTimeout(ctx, time.Second)
	defer end()
	_, got, e := client.Read(short)
	if e != nil || string(got) != "independent" {
		t.Fatal("slow session blocked unrelated client", e)
	}
	// Closing both peers cancels blocked producers and releases all route slots.
	silent.CloseNow()
	data.CloseNow()
	second.CloseNow()
	client.CloseNow()
	cancel()
	<-producerDone
	wait(t, func() bool { return f.b.Stats().Sessions == 0 })
}

func TestTwoRegistrationsCannotCrossAttachOrRevokeEachOther(t *testing.T) {
	f := setup(t)
	path := filepath.Join(filepath.Dir(f.cfg.Registry), "second-registration")
	if _, e := broker.Register(f.cfg, "Second logical agent", path); e != nil {
		t.Fatal(e)
	}
	raw, e := os.ReadFile(path)
	if e != nil {
		t.Fatal(e)
	}
	var other protocol.Registration
	if e = json.Unmarshal(raw, &other); e != nil {
		t.Fatal(e)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	registrations := []protocol.Registration{f.reg, other}
	controls := make([]*websocket.Conn, 2)
	clients := make([]*websocket.Conn, 2)
	data := make([]*websocket.Conn, 2)
	opens := make([]protocol.Open, 2)
	for i, reg := range registrations {
		control, _, e := f.dial(ctx, protocol.AgentPath(reg.Route), reg.AgentToken)
		if e != nil {
			t.Fatal(e)
		}
		controls[i] = control
		defer control.CloseNow()
		ready := make(chan *websocket.Conn, 1)
		go func() { c, _, _ := f.dial(ctx, protocol.ClientPath(reg.Route), reg.Admission); ready <- c }()
		_, raw, e = control.Read(ctx)
		if e != nil {
			t.Fatal(e)
		}
		if protocol.StrictJSON(raw, &opens[i], 2048) != nil {
			t.Fatal("open")
		}
		if i == 0 {
			if _, status, e := f.dial(ctx, protocol.AttachPath(other.Route, opens[0].Session), opens[0].Token); e == nil || status != 403 {
				t.Fatal("cross-route attachment")
			}
		}
		data[i], _, e = f.dial(ctx, protocol.AttachPath(reg.Route, opens[i].Session), opens[i].Token)
		if e != nil {
			t.Fatal(e)
		}
		defer data[i].CloseNow()
		clients[i] = <-ready
		if clients[i] == nil {
			t.Fatal("client attachment")
		}
		defer clients[i].CloseNow()
	}
	if _, status, e := f.dial(ctx, protocol.ClientPath(other.Route), f.reg.Admission); e == nil || status != 403 {
		t.Fatal("cross-route admission")
	}
	for i := range 2 {
		marker := []byte{byte('A' + i)}
		if e = clients[i].Write(ctx, websocket.MessageBinary, marker); e != nil {
			t.Fatal(e)
		}
		_, got, e := data[i].Read(ctx)
		if e != nil || !bytes.Equal(got, marker) {
			t.Fatal("cross-agent data")
		}
	}
	if e = broker.Revoke(f.cfg, f.reg.Route); e != nil {
		t.Fatal(e)
	}
	wait(t, func() bool { return f.b.Stats().Agents == 1 && f.b.Stats().Sessions == 1 })
	if e = data[1].Write(ctx, websocket.MessageBinary, []byte("still independent")); e != nil {
		t.Fatal(e)
	}
	_, got, e := clients[1].Read(ctx)
	if e != nil || string(got) != "still independent" {
		t.Fatal("revocation crossed registrations", e)
	}
}
