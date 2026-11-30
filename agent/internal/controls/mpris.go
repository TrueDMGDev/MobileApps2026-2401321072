package controls

import (
	"context"
	"errors"
	"math"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/godbus/dbus/v5"
)

const playerInterface = "org.mpris.MediaPlayer2.Player"
const playerPath = dbus.ObjectPath("/org/mpris/MediaPlayer2")

type MPRIS struct {
	mu     sync.Mutex
	conn   *dbus.Conn
	cancel context.CancelFunc
	dirty  atomic.Bool
	epoch  string
}

// Coalesce directly into one bit. The default library signal channel handler may
// create a goroutine per full-channel signal, which is unnecessary for invalidation.
type invalidationSignals struct{ dirty *atomic.Bool }

func (h invalidationSignals) DeliverSignal(_, _ string, _ *dbus.Signal) { h.dirty.Store(true) }

func (m *MPRIS) Changed() bool { return m.dirty.Load() }
func (m *MPRIS) Close() error {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.cancel != nil {
		m.cancel()
	}
	if m.conn != nil {
		return m.conn.Close()
	}
	return nil
}
func (m *MPRIS) connect(ctx context.Context) error {
	if m.conn != nil && m.conn.Connected() {
		return nil
	}
	if m.cancel != nil {
		m.cancel()
	}
	lifetime, cancelLifetime := context.WithCancel(context.Background())
	// Keep the established connection beyond a snapshot, but interrupt Auth/Hello
	// if the current discovery budget expires (the library closes on context end).
	stop := context.AfterFunc(ctx, cancelLifetime)
	c, e := dbus.ConnectSessionBus(dbus.WithContext(lifetime), dbus.WithSignalHandler(invalidationSignals{&m.dirty}))
	stop()
	if e != nil || ctx.Err() != nil {
		cancelLifetime()
		if c != nil {
			c.Close()
		}
		return Fault("backend_unavailable")
	}
	m.conn = c
	m.cancel = cancelLifetime
	var guid string
	if c.BusObject().CallWithContext(ctx, "org.freedesktop.DBus.GetId", 0).Store(&guid) != nil {
		c.Close()
		return Fault("backend_unavailable")
	}
	m.epoch = guid
	_ = c.AddMatchSignalContext(ctx, dbus.WithMatchInterface("org.freedesktop.DBus.Properties"), dbus.WithMatchObjectPath(playerPath))
	_ = c.AddMatchSignalContext(ctx, dbus.WithMatchInterface("org.freedesktop.DBus"), dbus.WithMatchMember("NameOwnerChanged"))
	return nil
}
func all(ctx context.Context, c *dbus.Conn, owner, iface string) (map[string]dbus.Variant, error) {
	var props map[string]dbus.Variant
	e := c.Object(owner, playerPath).CallWithContext(ctx, "org.freedesktop.DBus.Properties.GetAll", 0, iface).Store(&props)
	if len(props) > 64 {
		return nil, Fault("backend_failure")
	}
	return props, e
}
func (m *MPRIS) Snapshot(ctx context.Context) ([]Player, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	ctx, cancel := context.WithTimeout(ctx, 2500*time.Millisecond)
	defer cancel()
	if e := m.connect(ctx); e != nil {
		return nil, e
	}
	m.dirty.Store(false)
	var names []string
	if m.conn.BusObject().CallWithContext(ctx, "org.freedesktop.DBus.ListNames", 0).Store(&names) != nil {
		return nil, Fault("backend_unavailable")
	}
	sort.Strings(names)
	out := []Player{}
	for _, name := range names {
		if !strings.HasPrefix(name, "org.mpris.MediaPlayer2.") || len(name) > 200 {
			continue
		}
		if len(out) >= 8 {
			break
		}
		var owner string
		if m.conn.BusObject().CallWithContext(ctx, "org.freedesktop.DBus.GetNameOwner", 0, name).Store(&owner) != nil {
			continue
		}
		props, e := all(ctx, m.conn, owner, playerInterface)
		if e != nil {
			continue
		}
		root, e := all(ctx, m.conn, owner, "org.mpris.MediaPlayer2")
		if e != nil {
			continue
		}
		p, ok := parsePlayer(name, owner, m.epoch, root, props)
		if ok {
			out = append(out, p)
		}
	}
	if ctx.Err() != nil {
		return nil, Fault("backend_unavailable")
	}
	return out, nil
}
func variantString(v dbus.Variant, max int) string { s, _ := v.Value().(string); return text(s, max) }
func parsePlayer(bus, owner, epoch string, root, props map[string]dbus.Variant) (Player, bool) {
	p := Player{ID: opaque("p.", bus), Instance: opaque("i.", epoch+owner), Name: variantString(root["Identity"], 64), Playback: variantString(props["PlaybackStatus"], 16), Controls: []string{}, bus: bus, owner: owner}
	if p.Name == "" {
		p.Name = "Media player"
	}
	if p.Playback != "Playing" && p.Playback != "Paused" && p.Playback != "Stopped" {
		return p, false
	}
	metadata, _ := props["Metadata"].Value().(map[string]dbus.Variant)
	p.Title = variantString(metadata["xesam:title"], 256)
	p.Album = variantString(metadata["xesam:album"], 256)
	artists, _ := metadata["xesam:artist"].Value().([]string)
	if len(artists) <= 8 {
		p.Artist = text(strings.Join(artists, ", "), 256)
	}
	track, _ := metadata["mpris:trackid"].Value().(dbus.ObjectPath)
	if track.IsValid() && len(track) <= 512 && track != "/org/mpris/MediaPlayer2/TrackList/NoTrack" {
		p.track = string(track)
		p.TrackID = opaque("t.", p.Instance+string(track))
	}
	millis := func(v dbus.Variant) *int64 {
		n, ok := v.Value().(int64)
		if !ok || n < 0 || n > 7*24*3600*1000000 {
			return nil
		}
		n /= 1000
		return &n
	}
	p.DurationMS = millis(metadata["mpris:length"])
	p.PositionMS = millis(props["Position"])
	can, _ := props["CanControl"].Value().(bool)
	if can {
		for property, commands := range map[string][]string{"CanPlay": {"play"}, "CanPause": {"pause"}, "CanGoNext": {"next"}, "CanGoPrevious": {"previous"}, "CanSeek": {"seek"}} {
			yes, _ := props[property].Value().(bool)
			if yes {
				for _, command := range commands {
					if command != "seek" || p.TrackID != "" {
						p.Controls = append(p.Controls, command)
					}
				}
			}
		}
		canPlay, _ := props["CanPlay"].Value().(bool)
		canPause, _ := props["CanPause"].Value().(bool)
		if (p.Playback == "Playing" && canPause) || (p.Playback != "Playing" && canPlay) {
			p.Controls = append(p.Controls, "play_pause")
		}
		p.Controls = append(p.Controls, "stop")
		if v, ok := props["Shuffle"].Value().(bool); ok {
			p.Shuffle = &v
			p.Controls = append(p.Controls, "shuffle")
		}
		if v, ok := props["LoopStatus"].Value().(string); ok && (v == "None" || v == "Track" || v == "Playlist") {
			p.Repeat = &v
			p.Controls = append(p.Controls, "repeat")
		}
		if v, ok := props["Volume"].Value().(float64); ok && !math.IsNaN(v) && !math.IsInf(v, 0) && v >= 0 {
			v = math.Min(100, v*100)
			p.Volume = &v
			p.Controls = append(p.Controls, "volume")
		}
	}
	p.artSource = variantString(metadata["mpris:artUrl"], 2048)
	sort.Strings(p.Controls)
	return p, true
}
func (m *MPRIS) Command(ctx context.Context, p Player, q Operation) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.conn == nil || !m.conn.Connected() {
		return Fault("player_unavailable")
	}
	var owner string
	if m.conn.BusObject().CallWithContext(ctx, "org.freedesktop.DBus.GetNameOwner", 0, p.bus).Store(&owner) != nil || owner != p.owner {
		return Fault("player_unavailable")
	}
	// Always address the captured unique owner, never a replacement on the well-known name.
	object := m.conn.Object(owner, playerPath)
	var method string
	var args []any
	switch q.Command {
	case "play":
		method = "Play"
	case "pause":
		method = "Pause"
	case "play_pause":
		method = "PlayPause"
	case "stop":
		method = "Stop"
	case "next":
		method = "Next"
	case "previous":
		method = "Previous"
	case "seek":
		var current dbus.Variant
		if object.CallWithContext(ctx, "org.freedesktop.DBus.Properties.Get", 0, playerInterface, "Metadata").Store(&current) != nil {
			return Fault("player_unavailable")
		}
		metadata, _ := current.Value().(map[string]dbus.Variant)
		track, _ := metadata["mpris:trackid"].Value().(dbus.ObjectPath)
		if string(track) != p.track || q.TrackID != p.TrackID || p.DurationMS == nil || *q.PositionMS > *p.DurationMS {
			return Fault("stale_target")
		}
		method = "SetPosition"
		args = []any{track, *q.PositionMS * 1000}
	case "shuffle", "repeat", "volume":
		property := map[string]string{"shuffle": "Shuffle", "repeat": "LoopStatus", "volume": "Volume"}[q.Command]
		var value any
		switch q.Command {
		case "shuffle":
			value = *q.Shuffle
		case "repeat":
			value = *q.Repeat
		case "volume":
			value = *q.Volume / 100
		}
		err := object.CallWithContext(ctx, "org.freedesktop.DBus.Properties.Set", 0, playerInterface, property, dbus.MakeVariant(value)).Err
		return mediaError(err)
	default:
		return Fault("unsupported")
	}
	return mediaError(object.CallWithContext(ctx, playerInterface+"."+method, 0, args...).Err)
}
func mediaError(err error) error {
	if err == nil {
		return nil
	}
	var e dbus.Error
	if errors.As(err, &e) {
		switch e.Name {
		case "org.freedesktop.DBus.Error.AccessDenied":
			return Fault("permission_denied")
		case "org.freedesktop.DBus.Error.UnknownMethod", "org.freedesktop.DBus.Error.NotSupported":
			return Fault("unsupported")
		case "org.freedesktop.DBus.Error.NameHasNoOwner", "org.freedesktop.DBus.Error.ServiceUnknown":
			return Fault("player_unavailable")
		}
	}
	if errors.Is(err, context.Canceled) || errors.Is(err, context.DeadlineExceeded) {
		return Fault("unknown_outcome")
	}
	return Fault("backend_failure")
}
