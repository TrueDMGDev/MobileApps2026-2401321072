package api

import (
	"context"
	"crypto/tls"
	"encoding/json"
	"fmt"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/actions"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/controls"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/provision"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/telemetry"
)

// Explicit opt-in loopback fixture. It contains production TLS/authentication/API/
// permissions/deduplication and mutable in-memory providers only, never host controls.
func TestM34EmulatorFixture(t *testing.T) {
	dir := os.Getenv("DECKLINE_M34_FIXTURE")
	if dir == "" {
		t.Skip("explicit isolated emulator fixture only")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 12*time.Minute)
	defer cancel()
	store := provision.Store{Dir: filepath.Join(dir, fmt.Sprintf("fixture-agent-%d", time.Now().UnixNano()))}
	if err := store.SetupLocal(provision.Settings{Name: "M34 controlled fixture", Listen: "127.0.0.1:18874"}); err != nil {
		t.Fatal(err)
	}
	settings, _ := store.Load()
	hub := telemetry.NewHub(telemetry.Snapshot{Type: "telemetry", APIVersion: 1, Timestamp: time.Now().UTC(), GPUs: []telemetry.GPU{}})
	server := New(ctx, store, hub, Info{ID: settings.ID, Name: settings.Name, Version: "0.7.0", APIVersion: 1, OS: "Linux fixture", CPUModel: "Controlled CPU", GPUs: []telemetry.GPU{}, Capabilities: []string{"telemetry", "actions.v1", "media.v1", "audio.v1"}})
	server.Controls = controlFixture(t, store)
	server.Controls.MediaProvider.(*fixtureMedia).disappearAfter = 2
	manager, err := actions.New(ctx, actions.Store{Dir: store.Dir}, actions.Linux{}, store.ClientActive)
	if err != nil {
		t.Fatal(err)
	}
	defer manager.Close()
	server.Actions = manager
	listener, err := net.Listen("tcp", "127.0.0.1:18874")
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	cert, key, _ := store.TLSFiles()
	pair, err := tls.LoadX509KeyPair(cert, key)
	if err != nil {
		t.Fatal(err)
	}
	httpServer := &http.Server{Handler: server, TLSConfig: &tls.Config{Certificates: []tls.Certificate{pair}, MinVersion: tls.VersionTLS12}, ReadHeaderTimeout: 3 * time.Second}
	defer httpServer.Close()
	go httpServer.Serve(tls.NewListener(listener, httpServer.TLSConfig))
	ticker := time.NewTicker(100 * time.Millisecond)
	defer ticker.Stop()
	write := func(name string, value any) {
		b, _ := json.Marshal(value)
		if os.WriteFile(filepath.Join(dir, name), b, 0600) != nil {
			t.Fatal("fixture artifact")
		}
	}
	granted := map[string]bool{}
	lastSample := time.Time{}
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			if time.Since(lastSample) >= time.Second {
				snapshot := hub.Latest()
				snapshot.Timestamp = time.Now().UTC()
				hub.Publish(snapshot)
				lastSample = time.Now()
			}
			if _, err := os.Stat(filepath.Join(dir, "fixture-stop")); err == nil {
				return
			}
			if _, err := os.Stat(filepath.Join(dir, "fixture-pair-request")); err == nil {
				os.Remove(filepath.Join(dir, "fixture-pair-request"))
				p, err := store.CreatePairing("", time.Now())
				if err != nil {
					t.Fatal(err)
				}
				write("fixture-pair-private.json", p)
			}
			clients, _ := store.Clients()
			for _, c := range clients {
				if granted[c.ID] {
					continue
				}
				for _, permission := range controls.Permissions {
					if err := server.Controls.Policy.Grant(c.ID, permission, "*", true); err != nil {
						t.Fatal(err)
					}
				}
				granted[c.ID] = true
			}
			media := server.Controls.MediaProvider.(*fixtureMedia)
			if _, err := os.Stat(filepath.Join(dir, "fixture-player-gone")); err == nil {
				media.mu.Lock()
				media.unavailable = true
				media.mu.Unlock()
			}
			if len(granted) > 0 {
				audio := server.Controls.AudioProvider.(*fixtureAudio)
				media.mu.Lock()
				audio.mu.Lock()
				write("fixture-observed.json", map[string]any{"next": media.next, "playback": media.playback, "volume": audio.volume, "mute": audio.mute, "inputMute": audio.inputMute, "defaultOutput": audio.defaultOutput, "audioCalls": audio.calls})
				audio.mu.Unlock()
				media.mu.Unlock()
			}
		}
	}
}
