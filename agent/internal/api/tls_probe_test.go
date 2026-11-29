package api

import (
	"bytes"
	"context"
	"crypto/tls"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/provision"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/telemetry"
	"log"
	"net"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

type safeLog struct {
	sync.Mutex
	bytes.Buffer
}

func (b *safeLog) Write(p []byte) (int, error) { b.Lock(); defer b.Unlock(); return b.Buffer.Write(p) }
func (b *safeLog) text() string                { b.Lock(); defer b.Unlock(); return b.Buffer.String() }
func TestAbandonedTCPProbeProducesEOFWithoutBreakingTLSAuthentication(t *testing.T) {
	s := provision.Store{Dir: filepath.Join(t.TempDir(), "agent")}
	token, e := s.Initialize(provision.Settings{Name: "Synthetic", Listen: "127.0.0.1:8765"})
	if e != nil {
		t.Fatal(e)
	}
	cfg, _ := s.Load()
	server := httptest.NewUnstartedServer(New(context.Background(), s, telemetry.NewHub(telemetry.Snapshot{}), Info{ID: cfg.ID, Name: cfg.Name, APIVersion: 1}))
	cert, key, _ := s.TLSFiles()
	pair, e := tls.LoadX509KeyPair(cert, key)
	if e != nil {
		t.Fatal(e)
	}
	server.TLS = &tls.Config{Certificates: []tls.Certificate{pair}, MinVersion: tls.VersionTLS12}
	var logs safeLog
	server.Config.ErrorLog = log.New(&logs, "", 0)
	server.StartTLS()
	defer server.Close()
	probe, e := net.Dial("tcp", server.Listener.Addr().String())
	if e != nil {
		t.Fatal(e)
	}
	probe.Close()
	until := time.Now().Add(time.Second)
	for !strings.Contains(logs.text(), "EOF") && time.Now().Before(until) {
		time.Sleep(time.Millisecond)
	}
	if !strings.Contains(logs.text(), "TLS handshake error") || !strings.Contains(logs.text(), "EOF") {
		t.Fatal("probe cancellation not reproduced")
	}
	for _, valid := range []bool{true, false} {
		q, _ := http.NewRequest("GET", server.URL+"/api/v1/info", nil)
		if valid {
			q.Header.Set("Authorization", "Bearer "+token)
		}
		response, e := server.Client().Do(q)
		if e != nil {
			t.Fatal(e)
		}
		response.Body.Close()
		want := 401
		if valid {
			want = 200
		}
		if response.StatusCode != want {
			t.Fatal("authentication changed after EOF")
		}
	}
	if strings.Contains(logs.text(), token) {
		t.Fatal("credential in TLS error log")
	}
}
