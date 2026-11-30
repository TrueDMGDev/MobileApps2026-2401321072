package controls

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/actions"
	"github.com/godbus/dbus/v5"
)

func ptr[T any](v T) *T    { return &v }
func request(n int) string { return fmt.Sprintf("00000000-0000-0000-0000-%012d", n) }

type fakeMedia struct {
	mu      sync.Mutex
	players []Player
	calls   int
	reads   int
	err     error
	block   chan struct{}
}

func (m *fakeMedia) Snapshot(context.Context) ([]Player, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.reads++
	return append([]Player{}, m.players...), nil
}
func (m *fakeMedia) Command(ctx context.Context, p Player, q Operation) error {
	m.mu.Lock()
	m.calls++
	m.mu.Unlock()
	if m.block != nil {
		select {
		case <-m.block:
		case <-ctx.Done():
			return ctx.Err()
		}
	}
	if m.err != nil {
		return m.err
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	for i := range m.players {
		if m.players[i].ID == p.ID {
			switch q.Command {
			case "pause":
				m.players[i].Playback = "Paused"
			case "play":
				m.players[i].Playback = "Playing"
			case "next":
				m.players[i].Title = "Next fixture"
			case "seek":
				m.players[i].PositionMS = q.PositionMS
			case "shuffle":
				m.players[i].Shuffle = q.Shuffle
			case "repeat":
				m.players[i].Repeat = q.Repeat
			}
		}
	}
	return nil
}
func (m *fakeMedia) Close() error { return nil }

type fakeAudio struct {
	state AudioState
	calls int
}

func (a *fakeAudio) Snapshot(context.Context) (AudioState, error) { return a.state, nil }
func (a *fakeAudio) Command(_ context.Context, t Target, q Operation) error {
	a.calls++
	for i, v := range a.state.Targets {
		if v.ID == t.ID {
			switch q.Command {
			case "volume":
				a.state.Targets[i].Volume = *q.Volume
			case "mute":
				a.state.Targets[i].Mute = *q.Mute
			case "default":
				if t.Kind == "input" {
					a.state.DefaultInput = t.ID
				} else {
					a.state.DefaultOutput = t.ID
				}
			}
		}
	}
	return nil
}
func fixture(t *testing.T) (*Service, *fakeMedia, *fakeAudio, map[string]bool) {
	t.Helper()
	dir := t.TempDir()
	os.Chmod(dir, 0700)
	m := &fakeMedia{players: []Player{{ID: "player", Instance: "instance", Name: "Fixture", Playback: "Playing", Title: "Fixture track", TrackID: "track", DurationMS: ptr(int64(10000)), PositionMS: ptr(int64(500)), Controls: []string{"play", "pause", "play_pause", "next", "previous", "stop", "seek", "shuffle", "repeat", "volume"}}}}
	a := &fakeAudio{state: AudioState{Targets: []Target{{ID: "output", Kind: "output", Name: "Fixture output", Volume: 40, Mute: true}, {ID: "input", Kind: "input", Name: "Fixture microphone", Volume: 30, Mute: true}, {ID: "stream", Kind: "stream", Name: "Fixture application", Volume: 50}}, DefaultOutput: "output", DefaultInput: "input"}}
	active := map[string]bool{"one": true, "two": true}
	s, e := New(actions.Store{Dir: dir}, m, a, func(c string) bool { return active[c] })
	if e != nil {
		t.Fatal(e)
	}
	t.Cleanup(s.Close)
	return s, m, a, active
}
func grants(t *testing.T, s *Service, client string, permissions ...string) {
	t.Helper()
	for _, p := range permissions {
		if e := s.Policy.Grant(client, p, "*", true); e != nil {
			t.Fatal(e)
		}
	}
}
func TestPermissionsSeparateReadControlAndClientsAndPreserveActionFile(t *testing.T) {
	s, m, _, active := fixture(t)
	ctx := context.Background()
	action := actions.Definition{ID: "local", Name: "Existing action", Type: "command", Executable: "/bin/true", TimeoutSeconds: 1}
	if e := s.Policy.Store.Put(action, false); e != nil {
		t.Fatal(e)
	}
	before, _ := os.ReadFile(filepath.Join(s.Policy.Store.Dir, "actions.json"))
	if _, e := s.Media(ctx, "one"); e != Fault("permission_denied") {
		t.Fatal(e)
	}
	if m.reads != 0 {
		t.Fatal("unauthorized provider access")
	}
	grants(t, s, "one", "media.read", "audio.read")
	state, e := s.Media(ctx, "one")
	if e != nil || len(state.Players) != 1 || len(state.Players[0].Controls) != 0 {
		t.Fatal(state, e)
	}
	q := Operation{RequestID: request(1), Target: "player", Instance: "instance", Command: "pause"}
	if _, e = s.Command(ctx, "one", "media", q); e != Fault("permission_denied") {
		t.Fatal(e)
	}
	grants(t, s, "one", "media.control")
	r, e := s.Command(ctx, "one", "media", q)
	if e != nil || r.Status != "accepted" || m.players[0].Playback != "Paused" {
		t.Fatal(r, e)
	}
	if _, e = s.Media(ctx, "two"); e != Fault("permission_denied") {
		t.Fatal("client isolation", e)
	}
	active["one"] = false
	if _, e = s.Command(ctx, "one", "media", q); e != Fault("permission_denied") {
		t.Fatal("revoked duplicate", e)
	}
	after, _ := os.ReadFile(filepath.Join(s.Policy.Store.Dir, "actions.json"))
	if string(before) != string(after) {
		t.Fatal("action grants/definitions changed")
	}
	if e = s.Policy.Grant("one", "remote.shell", "*", true); e == nil {
		t.Fatal("unknown permission")
	}
	if e = s.Policy.Grant("one", "media.read", "../path", true); e == nil {
		t.Fatal("invalid target")
	}
	info, _ := os.Stat(filepath.Join(s.Policy.Store.Dir, "controls-permissions.json"))
	if info.Mode().Perm() != 0600 {
		t.Fatal(info.Mode())
	}
}
func TestReadOnlyTargetGrantsFilterMetadataAndControlCapabilities(t *testing.T) {
	s, m, _, _ := fixture(t)
	m.players = append(m.players, Player{ID: "private", Name: "Private track", Playback: "Playing"})
	if e := s.Policy.Grant("one", "media.read", "player", true); e != nil {
		t.Fatal(e)
	}
	state, e := s.Media(context.Background(), "one")
	if e != nil || len(state.Players) != 1 || state.Active != "player" {
		t.Fatal(state, e)
	}
	if e = s.Policy.Grant("one", "audio.read", "input", true); e != nil {
		t.Fatal(e)
	}
	audio, e := s.Audio(context.Background(), "one")
	if e != nil || len(audio.Targets) != 1 || audio.DefaultOutput != "" || audio.Targets[0].Controls == nil {
		t.Fatal(audio, e)
	}
	if e = s.Policy.Grant("one", "audio.read", "input", false); e != nil {
		t.Fatal(e)
	}
	if _, e = s.Audio(context.Background(), "one"); e != Fault("permission_denied") {
		t.Fatal(e)
	}
}
func TestControlsDeduplicateAcrossRestartAndNeverReplayUnknown(t *testing.T) {
	s, m, _, _ := fixture(t)
	grants(t, s, "one", "media.read", "media.control")
	q := Operation{RequestID: request(2), Target: "player", Instance: "instance", Command: "next"}
	a, e := s.Command(context.Background(), "one", "media", q)
	if e != nil {
		t.Fatal(e)
	}
	b, e := s.Command(context.Background(), "one", "media", q)
	if e != nil || a != b || m.calls != 1 {
		t.Fatal("duplicate", e)
	}
	q.Command = "previous"
	if _, e = s.Command(context.Background(), "one", "media", q); e != Fault("request_conflict") {
		t.Fatal(e)
	}
	q.Command = "next"
	restarted, e := New(s.Policy.Store, m, nil, func(string) bool { return true })
	if e != nil {
		t.Fatal(e)
	}
	defer restarted.Close()
	if _, e = restarted.Command(context.Background(), "one", "media", q); e != nil || m.calls != 1 {
		t.Fatal("restart replay", e)
	}
	m.err = context.DeadlineExceeded
	q.RequestID = request(3)
	r, e := s.Command(context.Background(), "one", "media", q)
	if e != nil || r.Status != "unknown_outcome" {
		t.Fatal(r, e)
	}
	m.err = Fault("unknown_outcome")
	q.RequestID = request(4)
	r, e = s.Command(context.Background(), "one", "media", q)
	if e != nil || r.Status != "unknown_outcome" {
		t.Fatal(r, e)
	}
	m.err = nil
	if _, e = s.Command(context.Background(), "one", "media", q); e != nil || m.calls != 3 {
		t.Fatal("unknown replay", e)
	}
	s.Policy.Grant("one", "media.control", "*", false)
	if _, e = s.Command(context.Background(), "one", "media", q); e != Fault("permission_denied") {
		t.Fatal(e)
	}
}
func TestAudioMuteIndependentVolumeAndTargetPermissions(t *testing.T) {
	s, _, a, _ := fixture(t)
	grants(t, s, "one", "audio.read", "audio.output")
	q := Operation{RequestID: request(5), Target: "output", Command: "volume", Volume: ptr(60.0)}
	if r, e := s.Command(context.Background(), "one", "audio", q); e != nil || r.Status != "accepted" || a.state.Targets[0].Volume != 60 || !a.state.Targets[0].Mute {
		t.Fatal(r, e, "volume unmuted output")
	}
	q.Target = "input"
	q.RequestID = request(6)
	if _, e := s.Command(context.Background(), "one", "audio", q); e != Fault("permission_denied") {
		t.Fatal("input escalation", e)
	}
	grants(t, s, "one", "audio.input")
	q.Volume = nil
	q.Mute = ptr(false)
	q.Command = "mute"
	if _, e := s.Command(context.Background(), "one", "audio", q); e != nil || a.state.Targets[1].Mute {
		t.Fatal("explicit input unmute", e)
	}
	grants(t, s, "one", "audio.stream", "audio.defaults")
	q.Target = "stream"
	q.RequestID = request(7)
	if _, e := s.Command(context.Background(), "one", "audio", q); e != nil {
		t.Fatal(e)
	}
	q.Target = "input"
	q.Command = "default"
	q.Mute = nil
	q.RequestID = request(8)
	if _, e := s.Command(context.Background(), "one", "audio", q); e != nil || a.state.DefaultInput != "input" {
		t.Fatal(e)
	}
	q.Target = "stream"
	q.RequestID = request(9)
	if _, e := s.Command(context.Background(), "one", "audio", q); e != Fault("unsupported") {
		t.Fatal(e)
	}
	q.Target = "gone"
	if _, e := s.Command(context.Background(), "one", "audio", q); e != Fault("target_unavailable") {
		t.Fatal(e)
	}
}
func TestSeekInstanceCapabilitiesAndStrictOperationValidation(t *testing.T) {
	s, m, _, _ := fixture(t)
	grants(t, s, "one", "media.read", "media.control")
	q := Operation{RequestID: request(10), Target: "player", Instance: "instance", Command: "seek", TrackID: "track", PositionMS: ptr(int64(5000))}
	if _, e := s.Command(context.Background(), "one", "media", q); e != nil || *m.players[0].PositionMS != 5000 {
		t.Fatal(e)
	}
	q.TrackID = "stale"
	q.RequestID = request(11)
	if _, e := s.Command(context.Background(), "one", "media", q); e != Fault("stale_target") {
		t.Fatal(e)
	}
	q.TrackID = "track"
	q.PositionMS = ptr(int64(11000))
	if _, e := s.Command(context.Background(), "one", "media", q); e != Fault("stale_target") {
		t.Fatal(e)
	}
	q.PositionMS = ptr(int64(500))
	q.Instance = "other"
	if _, e := s.Command(context.Background(), "one", "media", q); e != Fault("stale_target") {
		t.Fatal(e)
	}
	q.Instance = "instance"
	m.players[0].Controls = []string{}
	if _, e := s.Command(context.Background(), "one", "media", q); e != Fault("unsupported") {
		t.Fatal(e)
	}
	for _, bad := range []Operation{{RequestID: "bad", Target: "x", Command: "mute", Mute: ptr(true)}, {RequestID: request(1), Target: "../x", Command: "mute", Mute: ptr(true)}, {RequestID: request(1), Target: "x", Command: "volume", Volume: ptr(-1.0)}, {RequestID: request(1), Target: "x", Command: "volume", Volume: ptr(101.0)}, {RequestID: request(1), Target: "x", Command: "mute"}, {RequestID: request(1), Target: "x", Command: "default", Mute: ptr(true)}} {
		if bad.Validate("audio") == nil {
			t.Fatal("malformed operation accepted", bad)
		}
	}
}
func TestStickySelectionAndMalformedMetadata(t *testing.T) {
	players := []Player{{ID: "a", Playback: "Playing"}, {ID: "b", Playback: "Playing"}}
	if automatic(players, "b") != "b" || automatic(players, "") != "a" {
		t.Fatal("unstable selection")
	}
	players[1].Playback = "Paused"
	if automatic(players, "b") != "a" {
		t.Fatal("playing preference")
	}
	players[0].Playback = "Stopped"
	if automatic(players, "b") != "b" {
		t.Fatal("stable idle")
	}
	if automatic(nil, "b") != "" {
		t.Fatal("missing")
	}
	props := map[string]dbus.Variant{"PlaybackStatus": dbus.MakeVariant("Playing"), "CanControl": dbus.MakeVariant(true), "CanSeek": dbus.MakeVariant(true), "CanPlay": dbus.MakeVariant(true), "Shuffle": dbus.MakeVariant(false), "LoopStatus": dbus.MakeVariant("None"), "Volume": dbus.MakeVariant(0.5), "Position": dbus.MakeVariant(int64(1000000)), "Metadata": dbus.MakeVariant(map[string]dbus.Variant{"mpris:trackid": dbus.MakeVariant(dbus.ObjectPath("/fixture/track")), "mpris:length": dbus.MakeVariant(int64(10000000)), "xesam:title": dbus.MakeVariant("Fixture"), "xesam:artist": dbus.MakeVariant([]string{"One", "Two"})})}
	p, ok := parsePlayer("org.mpris.MediaPlayer2.fixture", ":1.2", "bus", map[string]dbus.Variant{}, props)
	if !ok || p.Title != "Fixture" || p.Artist != "One, Two" || *p.PositionMS != 1000 || !supports(p, "seek") {
		t.Fatal(p)
	}
	raw, _ := json.Marshal(p)
	if strings.Contains(string(raw), "/fixture") || strings.Contains(string(raw), ":1.2") {
		t.Fatal("local internals exposed")
	}
	props["CanPause"] = dbus.MakeVariant(true)
	props["CanPlay"] = dbus.MakeVariant(false)
	props["PlaybackStatus"] = dbus.MakeVariant("Paused")
	paused, _ := parsePlayer("x", "owner", "bus", nil, props)
	if supports(paused, "play_pause") {
		t.Fatal("toggle exposed without CanPlay while paused")
	}
	props["PlaybackStatus"] = dbus.MakeVariant("Playing")
	playing, _ := parsePlayer("x", "owner", "bus", nil, props)
	if !supports(playing, "play_pause") {
		t.Fatal("pause toggle unavailable")
	}
	props["PlaybackStatus"] = dbus.MakeVariant("invalid")
	if _, ok = parsePlayer("x", "owner", "bus", nil, props); ok {
		t.Fatal("invalid playback")
	}
	props["PlaybackStatus"] = dbus.MakeVariant("Paused")
	props["Metadata"] = dbus.MakeVariant("wrong type")
	p, ok = parsePlayer("x", "owner", "bus", nil, props)
	if !ok || p.Title != "" || supports(p, "seek") {
		t.Fatal("malformed metadata", p)
	}
	if mediaError(errors.New("private error text")) != Fault("backend_failure") {
		t.Fatal("error sanitization")
	}
}
func TestControlConcurrencyBudgetsCacheAndJournalCorruption(t *testing.T) {
	s, m, _, active := fixture(t)
	for _, client := range []string{"one", "two", "three", "four", "five"} {
		active[client] = true
		grants(t, s, client, "media.read", "media.control")
	}
	m.block = make(chan struct{})
	done := make(chan struct{}, 4)
	for i, c := range []string{"one", "two", "three", "four"} {
		go func(c string, n int) {
			s.Command(context.Background(), c, "media", Operation{RequestID: request(n), Target: "player", Instance: "instance", Command: "pause"})
			done <- struct{}{}
		}(c, i+20)
	}
	until := time.Now().Add(time.Second)
	for {
		m.mu.Lock()
		n := m.calls
		m.mu.Unlock()
		if n == 4 {
			break
		}
		if time.Now().After(until) {
			t.Fatal("workers not started")
		}
		time.Sleep(time.Millisecond)
	}
	if _, e := s.Command(context.Background(), "five", "media", Operation{RequestID: request(30), Target: "player", Instance: "instance", Command: "pause"}); e != Fault("control_busy") {
		t.Fatal(e)
	}
	close(m.block)
	for i := 0; i < 4; i++ {
		<-done
	}
	m.block = nil
	now := time.Now()
	s.Now = func() time.Time { return now }
	for i := 0; i < 59; i++ {
		if _, e := s.Command(context.Background(), "one", "media", Operation{RequestID: request(i + 100), Target: "player", Instance: "instance", Command: "pause"}); e != nil {
			t.Fatal(i, e)
		}
	}
	if _, e := s.Command(context.Background(), "one", "media", Operation{RequestID: request(999), Target: "player", Instance: "instance", Command: "pause"}); e != Fault("control_limited") {
		t.Fatal(e)
	}
	now = now.Add(time.Minute)
	if _, e := s.Command(context.Background(), "one", "media", Operation{RequestID: request(1000), Target: "player", Instance: "instance", Command: "pause"}); e != nil {
		t.Fatal(e)
	}
	m.mu.Lock()
	reads := m.reads
	m.mu.Unlock()
	s.Media(context.Background(), "one")
	s.Media(context.Background(), "one")
	m.mu.Lock()
	after := m.reads
	m.mu.Unlock()
	if after > reads+1 {
		t.Fatal("unbounded reads")
	}
	os.WriteFile(filepath.Join(s.Policy.Store.Dir, "controls-operations.json"), []byte(`{"version":2,"entries":[]}`), 0600)
	if _, e := New(s.Policy.Store, m, nil, func(string) bool { return true }); e == nil {
		t.Fatal("invalid journal accepted")
	}
}

func TestActivePlayerSelectionRemainsIndependentAtClientCapacity(t *testing.T) {
	service, media, _, active := fixture(t)
	second := media.players[0]
	second.ID = "second"
	media.players = append(media.players, second)
	clients := []string{}
	for i := 0; i < 32; i++ {
		id := fmt.Sprintf("client%02d", i)
		clients = append(clients, id)
		active[id] = true
		grants(t, service, id, "media.read")
		service.selected[id] = "second"
	}
	for _, id := range clients {
		state, err := service.Media(context.Background(), id)
		if err != nil || state.Active != "second" {
			t.Fatal("selection changed at capacity", err, state.Active)
		}
		if len(service.selected) != 32 {
			t.Fatal("an existing client evicted another client's selection")
		}
	}
}
