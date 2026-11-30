package api

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"strings"
	"sync"
	"testing"

	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/actions"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/controls"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/provision"
)

// These providers mutate only test memory, never the desktop session or mixer.
type fixtureMedia struct {
	mu             sync.Mutex
	next           int
	playback       string
	unavailable    bool
	disappearAfter int
}

func (f *fixtureMedia) Snapshot(context.Context) ([]controls.Player, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.unavailable {
		return []controls.Player{}, nil
	}
	title := "Controlled track"
	if f.next > 0 {
		title = fmt.Sprintf("Controlled track %d", f.next)
	}
	duration, position := int64(180000), int64(1000)
	return []controls.Player{{ID: "player", Instance: "instance", Name: "Controlled player", Title: title, Artist: "Fixture artist", Album: "Fixture album", DurationMS: &duration, PositionMS: &position, Playback: f.playback, TrackID: "track", Controls: []string{"next", "pause", "play", "play_pause"}}}, nil
}
func (f *fixtureMedia) Command(_ context.Context, _ controls.Player, q controls.Operation) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	switch q.Command {
	case "next":
		f.next++
		if f.disappearAfter > 0 && f.next >= f.disappearAfter {
			f.unavailable = true
		}
	case "pause":
		f.playback = "Paused"
	case "play":
		f.playback = "Playing"
	case "play_pause":
		if f.playback == "Playing" {
			f.playback = "Paused"
		} else {
			f.playback = "Playing"
		}
	}
	return nil
}
func (f *fixtureMedia) Close() error { return nil }

type fixtureAudio struct {
	mu            sync.Mutex
	volume        float64
	mute          bool
	calls         int
	inputMute     bool
	defaultOutput string
	streamVolume  float64
	inputVolume   float64
}

func (f *fixtureAudio) Snapshot(context.Context) (controls.AudioState, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	output := f.defaultOutput
	if output == "" {
		output = "output"
	}
	return controls.AudioState{Targets: []controls.Target{{ID: "output", Kind: "output", Name: "Controlled output", Volume: f.volume, Mute: f.mute}, {ID: "output2", Kind: "output", Name: "Controlled headset", Volume: 25}, {ID: "input", Kind: "input", Name: "Controlled input", Volume: f.inputVolume, Mute: f.inputMute}, {ID: "stream", Kind: "stream", Name: "Controlled application", Volume: f.streamVolume}}, DefaultOutput: output, DefaultInput: "input"}, nil
}
func (f *fixtureAudio) Command(_ context.Context, t controls.Target, q controls.Operation) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.calls++
	if q.Command == "volume" {
		switch t.Kind {
		case "output":
			f.volume = *q.Volume
		case "input":
			f.inputVolume = *q.Volume
		case "stream":
			f.streamVolume = *q.Volume
		}
	}
	if q.Command == "default" && t.Kind == "output" {
		f.defaultOutput = t.ID
	}
	if q.Command == "mute" {
		if t.Kind == "input" {
			f.inputMute = *q.Mute
		} else {
			f.mute = *q.Mute
		}
	}
	return nil
}
func controlFixture(t *testing.T, store provision.Store) *controls.Service {
	t.Helper()
	s, e := controls.New(actions.Store{Dir: store.Dir}, &fixtureMedia{playback: "Playing"}, &fixtureAudio{volume: 40, mute: true, inputMute: true}, store.ClientActive)
	if e != nil {
		t.Fatal(e)
	}
	t.Cleanup(s.Close)
	return s
}
func verifyControlsAcrossTransports(t *testing.T, ctx context.Context, store provision.Store, handler *Server, base string, roots *x509.CertPool, relay *http.Client, issued provision.Issued, legacy string) {
	t.Helper()
	direct := &http.Client{Transport: &http.Transport{TLSClientConfig: &tls.Config{RootCAs: roots, MinVersion: tls.VersionTLS12}}, Timeout: 8 * 1000000000}
	defer direct.CloseIdleConnections()
	call := func(client *http.Client, token, method, path, body string) (int, []byte) {
		t.Helper()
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
			t.Fatal("response bounds", e)
		}
		return r.StatusCode, b
	}
	for _, token := range []string{legacy, issued.Token} {
		for _, path := range []string{"media", "audio"} {
			if code, _ := call(relay, token, "GET", path, ""); code != 403 {
				t.Fatal("telemetry permission escalation", code)
			}
		}
	}
	for _, permission := range controls.Permissions {
		if e := handler.Controls.Policy.Grant(issued.ClientID, permission, "*", true); e != nil {
			t.Fatal(e)
		}
	}
	if code, b := call(direct, issued.Token, "GET", "media", ""); code != 200 || !strings.Contains(string(b), "Controlled track") {
		t.Fatal(code, string(b))
	}
	next := `{"requestId":"00000000-0000-0000-0000-000000000101","target":"player","instance":"instance","command":"next"}`
	for _, client := range []*http.Client{direct, relay} {
		if code, b := call(client, issued.Token, "POST", "media/control", next); code != 202 || !strings.Contains(string(b), "accepted") {
			t.Fatal(code, string(b))
		}
	}
	media := handler.Controls.MediaProvider.(*fixtureMedia)
	media.mu.Lock()
	count := media.next
	media.mu.Unlock()
	if count != 1 {
		t.Fatal("cross-transport next duplicated", count)
	}
	for _, body := range []string{`{"requestId":"bad","target":"output","command":"volume","volume":50}`, `{"requestId":"00000000-0000-0000-0000-000000000102","target":"output","command":"volume","volume":101}`, `{"command":"shell","argv":["bad"]}`, `{"target":"output","target":"input"}`} {
		if code, _ := call(relay, issued.Token, "POST", "audio/control", body); code != 400 {
			t.Fatal("invalid command accepted", code)
		}
	}
	volume := `{"requestId":"00000000-0000-0000-0000-000000000103","target":"output","command":"volume","volume":50}`
	if code, _ := call(relay, issued.Token, "POST", "audio/control", volume); code != 202 {
		t.Fatal(code)
	}
	audio := handler.Controls.AudioProvider.(*fixtureAudio)
	audio.mu.Lock()
	if audio.volume != 50 || !audio.mute || audio.calls != 1 {
		t.Fatal("volume/mute/provider outcome")
	}
	audio.mu.Unlock()
	mute := `{"requestId":"00000000-0000-0000-0000-000000000104","target":"input","command":"mute","mute":false}`
	if code, _ := call(direct, issued.Token, "POST", "audio/control", mute); code != 202 {
		t.Fatal(code)
	}
	audio.mu.Lock()
	if audio.inputMute {
		t.Fatal("explicit microphone setting not observed")
	}
	audio.mu.Unlock()
	code, b := call(relay, issued.Token, "GET", "audio", "")
	var state controls.AudioState
	if code != 200 || json.Unmarshal(b, &state) != nil || state.Targets[0].Volume != 50 || !state.Targets[0].Mute {
		t.Fatal("observed state not synchronized", code, string(b))
	}
	handler.Controls.Policy.Grant(issued.ClientID, "media.control", "*", false)
	if code, _ := call(relay, issued.Token, "POST", "media/control", next); code != 403 {
		t.Fatal("revoked duplicate allowed", code)
	}
	if code, _ := call(relay, issued.Token, "GET", "telemetry", ""); code != 200 {
		t.Fatal("control revocation broke telemetry")
	}
}
