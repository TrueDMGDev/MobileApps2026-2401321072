package provision

import (
	"bytes"
	"compress/zlib"
	"encoding/base64"
	"encoding/json"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/broker"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/protocol"
	qr "github.com/piglig/go-qr/v2"
	"io"
	"os"
	"path/filepath"
	"strings"
	"syscall"
	"testing"
	"time"
)

func TestRelayConfigurationPreservesIdentityAndProducesBoundedQR(t *testing.T) {
	dir := t.TempDir()
	os.Chmod(dir, 0700)
	s := Store{Dir: filepath.Join(dir, "agent")}
	token, e := s.Initialize(Settings{Name: "Relay fixture", Listen: "127.0.0.1:8443"})
	if e != nil {
		t.Fatal(e)
	}
	identity, _ := s.read("agent.json")
	cert, _ := s.read("certificate.pem")
	reg := protocol.Registration{Version: 1, URL: "https://relay.example/", Route: protocol.Random(16), AgentToken: protocol.Random(32), Admission: protocol.Random(32)}
	bundle := filepath.Join(dir, "bundle")
	raw, _ := json.Marshal(reg)
	if e = broker.WriteNew(bundle, raw); e != nil {
		t.Fatal(e)
	}
	if e = s.ConfigureRelay(bundle, "127.0.0.1:22"); e == nil {
		t.Fatal("unrelated service allowed")
	}
	if e = s.ConfigureRelay(bundle, "127.0.0.1:8443"); e != nil {
		t.Fatal(e)
	}
	cfg, e := s.Relay()
	if e != nil || cfg.Registration.Admission != reg.Admission {
		t.Fatal("load relay")
	}
	after, _ := s.read("agent.json")
	afterCert, _ := s.read("certificate.pem")
	if !bytes.Equal(identity, after) || !bytes.Equal(cert, afterCert) || !s.Authorized(token) {
		t.Fatal("original provisioning changed")
	}
	lock, e := os.OpenFile(filepath.Join(s.Dir, "serve.lock"), os.O_RDWR, 0600)
	if e != nil {
		t.Fatal(e)
	}
	syscall.Flock(int(lock.Fd()), syscall.LOCK_EX|syscall.LOCK_NB)
	if s.ConfigureRelay(bundle, cfg.Destination) == nil {
		t.Fatal("configuration while serving")
	}
	syscall.Flock(int(lock.Fd()), syscall.LOCK_UN)
	lock.Close()
	p, e := s.CreatePairing("https://127.0.0.1:8443/", time.Now())
	if e != nil {
		t.Fatal(e)
	}
	direct, e := s.RelayPairing(p, true)
	if e != nil || direct.Version != 1 || direct.Relay != nil {
		t.Fatal("direct QR compatibility")
	}
	p, e = s.RelayPairing(p, false)
	if e != nil || p.Version != 2 || p.TLSEndpoint != p.Endpoints[0].URL {
		t.Fatal("relay QR")
	}
	text, e := EncodePairing(p)
	if e != nil || len(text) > 4096 || !strings.HasPrefix(text, "DLP2:") {
		t.Fatal("QR bounds")
	}
	compressed, _ := base64.RawURLEncoding.DecodeString(strings.TrimPrefix(text, "DLP2:"))
	z, e := zlib.NewReader(bytes.NewReader(compressed))
	if e != nil {
		t.Fatal(e)
	}
	clear, _ := io.ReadAll(io.LimitReader(z, 4097))
	z.Close()
	if bytes.Contains(clear, []byte(token)) || bytes.Contains(clear, []byte(reg.AgentToken)) {
		t.Fatal("permanent credentials leaked into QR")
	}
	var parsed Pairing
	if protocol.StrictJSON(clear, &parsed, 4096) != nil || parsed.Secret != p.Secret || parsed.Relay.Admission != reg.Admission {
		t.Fatal("compressed round trip")
	}
	code, e := qr.Encode(text)
	if e != nil {
		t.Fatal(e)
	}
	t.Logf("Fixture QR: %d encoded bytes, %d inflated bytes, %d terminal columns with quiet zone", len(text), len(clear), code.Size()+8)
}
