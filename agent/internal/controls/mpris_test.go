package controls

import (
	"bufio"
	"context"
	"io"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"testing"
	"time"

	"github.com/godbus/dbus/v5"
	"github.com/godbus/dbus/v5/prop"
)

// All exported methods below exist only on a private, temporary session bus.
// They never contact the owner's session or launch a real media application.
type fixturePlayer struct{ props *prop.Properties }

func (f *fixturePlayer) Play() *dbus.Error {
	f.props.SetMust(playerInterface, "PlaybackStatus", "Playing")
	return nil
}
func (f *fixturePlayer) Pause() *dbus.Error {
	f.props.SetMust(playerInterface, "PlaybackStatus", "Paused")
	return nil
}
func (f *fixturePlayer) PlayPause() *dbus.Error {
	if f.props.GetMust(playerInterface, "PlaybackStatus") == "Playing" {
		return f.Pause()
	}
	return f.Play()
}
func (f *fixturePlayer) Stop() *dbus.Error {
	f.props.SetMust(playerInterface, "PlaybackStatus", "Stopped")
	return nil
}
func (f *fixturePlayer) Next() *dbus.Error {
	f.props.SetMust(playerInterface, "Metadata", map[string]dbus.Variant{"mpris:trackid": dbus.MakeVariant(dbus.ObjectPath("/fixture/next")), "mpris:length": dbus.MakeVariant(int64(10000000)), "xesam:title": dbus.MakeVariant("Next fixture track")})
	return nil
}
func (f *fixturePlayer) Previous() *dbus.Error { return f.Next() }
func (f *fixturePlayer) SetPosition(track dbus.ObjectPath, position int64) *dbus.Error {
	f.props.SetMust(playerInterface, "Position", position)
	return nil
}
func TestNativeMPRISPrivateBusObservedControlsAndOwnerReplacement(t *testing.T) {
	daemon, e := exec.LookPath("dbus-daemon")
	if e != nil {
		t.Skip("private D-Bus fixture needs dbus-daemon")
	}
	dir, e := os.MkdirTemp("", "deckline-mpris-")
	if e != nil {
		t.Fatal(e)
	}
	defer os.RemoveAll(dir)
	cmd := exec.Command(daemon, "--session", "--nofork", "--print-address=1", "--address=unix:path="+filepath.Join(dir, "bus"))
	cmd.Stderr = io.Discard
	out, e := cmd.StdoutPipe()
	if e != nil {
		t.Fatal(e)
	}
	if e = cmd.Start(); e != nil {
		t.Fatal(e)
	}
	defer func() { cmd.Process.Kill(); cmd.Wait() }()
	addressCh := make(chan string, 1)
	go func() { line, _ := bufio.NewReader(out).ReadString('\n'); addressCh <- line }()
	var address string
	select {
	case address = <-addressCh:
	case <-time.After(3 * time.Second):
		t.Fatal("private bus startup timeout")
	}
	// Explicit address selection is process-local to this test and restored afterwards.
	address = address[:len(address)-1]
	t.Setenv("DBUS_SESSION_BUS_ADDRESS", address)
	makePlayer := func(name string) (*dbus.Conn, *fixturePlayer) {
		t.Helper()
		c, e := dbus.Connect(address)
		if e != nil {
			t.Fatal(e)
		}
		props, e := prop.Export(c, playerPath, prop.Map{"org.mpris.MediaPlayer2": {"Identity": {Value: "Controlled player", Emit: prop.EmitConst}}, playerInterface: {
			"PlaybackStatus": {Value: "Playing", Emit: prop.EmitTrue}, "CanControl": {Value: true}, "CanPlay": {Value: true}, "CanPause": {Value: true}, "CanGoNext": {Value: true}, "CanGoPrevious": {Value: true}, "CanSeek": {Value: true},
			"Position": {Value: int64(1000000)}, "Shuffle": {Value: false, Writable: true, Emit: prop.EmitTrue}, "LoopStatus": {Value: "None", Writable: true}, "Volume": {Value: 0.5, Writable: true},
			"Metadata": {Value: map[string]dbus.Variant{"mpris:trackid": dbus.MakeVariant(dbus.ObjectPath("/fixture/track")), "mpris:length": dbus.MakeVariant(int64(10000000)), "xesam:title": dbus.MakeVariant("Controlled fixture track")}},
		}})
		if e != nil {
			t.Fatal(e)
		}
		f := &fixturePlayer{props}
		if e = c.Export(f, playerPath, playerInterface); e != nil {
			t.Fatal(e)
		}
		if _, e = c.RequestName(name, dbus.NameFlagDoNotQueue); e != nil {
			t.Fatal(e)
		}
		return c, f
	}
	name := "org.mpris.MediaPlayer2.decklineFixture"
	first, f := makePlayer(name)
	defer first.Close()
	second, _ := makePlayer(name + "Other")
	defer second.Close()
	m := &MPRIS{}
	defer m.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	players, e := m.Snapshot(ctx)
	if e != nil || len(players) != 2 {
		t.Fatal(players, e)
	}
	p := players[0]
	if p.bus != name {
		p = players[1]
	}
	for _, command := range []string{"pause", "play", "play_pause", "stop", "previous", "next"} {
		if e = m.Command(ctx, p, Operation{Command: command}); e != nil {
			t.Fatal(command, e)
		}
	}
	if f.props.GetMust(playerInterface, "PlaybackStatus") != "Stopped" {
		t.Fatal("unobserved stop")
	}
	players, e = m.Snapshot(ctx)
	if e != nil {
		t.Fatal(e)
	}
	for _, v := range players {
		if v.ID == p.ID {
			p = v
		}
	}
	if p.Title != "Next fixture track" {
		t.Fatal("track change not observed")
	}
	if e = m.Command(ctx, p, Operation{Command: "seek", TrackID: p.TrackID, PositionMS: ptr(int64(5000))}); e != nil || f.props.GetMust(playerInterface, "Position") != int64(5000000) {
		t.Fatal("native seek", e)
	}
	if e = m.Command(ctx, p, Operation{Command: "seek", TrackID: "stale", PositionMS: ptr(int64(500))}); e != Fault("stale_target") {
		t.Fatal(e)
	}
	for _, q := range []Operation{{Command: "shuffle", Shuffle: ptr(true)}, {Command: "repeat", Repeat: ptr("Track")}, {Command: "volume", Volume: ptr(40.0)}} {
		if e = m.Command(ctx, p, q); e != nil {
			t.Fatal(q.Command, e)
		}
	}
	if f.props.GetMust(playerInterface, "Shuffle") != true || f.props.GetMust(playerInterface, "LoopStatus") != "Track" || f.props.GetMust(playerInterface, "Volume") != 0.4 {
		t.Fatal("property changes not observed")
	}
	if e = m.Command(ctx, p, Operation{Command: "shell"}); e != Fault("unsupported") {
		t.Fatal(e)
	}
	first.Close()
	replacement, _ := makePlayer(name)
	defer replacement.Close()
	if e = m.Command(ctx, p, Operation{Command: "pause"}); e != Fault("player_unavailable") {
		t.Fatal("command redirected to replacement", e)
	}
	players, e = m.Snapshot(ctx)
	if e != nil {
		t.Fatal(e)
	}
	found := false
	for _, v := range players {
		if v.ID == p.ID {
			found = true
			if v.Instance == p.Instance {
				t.Fatal("replacement instance reused")
			}
		}
	}
	if !found {
		t.Fatal("stable player did not return")
	}
}

func TestMPRISDiscoveryDeadlineClosesStalledSessionAuthentication(t *testing.T) {
	path := filepath.Join(t.TempDir(), "stalled-bus")
	listener, err := net.Listen("unix", path)
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	done := make(chan struct{})
	defer close(done)
	go func() {
		c, err := listener.Accept()
		if err != nil {
			return
		}
		defer c.Close()
		<-done // Deliberately never answer D-Bus Auth; no real session involved.
	}()
	t.Setenv("DBUS_SESSION_BUS_ADDRESS", "unix:path="+path)
	provider := &MPRIS{}
	defer provider.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 80*time.Millisecond)
	defer cancel()
	start := time.Now()
	if _, err := provider.Snapshot(ctx); err != Fault("backend_unavailable") {
		t.Fatal("stalled bus accepted", err)
	}
	if time.Since(start) > time.Second {
		t.Fatal("session authentication exceeded discovery deadline")
	}
}
