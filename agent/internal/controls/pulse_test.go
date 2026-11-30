package controls

import (
	"context"
	"encoding/json"
	"errors"
	"math"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

type pulseFixture struct {
	cookie, serial string
	volume         float64
	mute           bool
	commands       [][]string
	bad            string
}

func (f *pulseFixture) run(_ context.Context, args ...string) ([]byte, error) {
	f.commands = append(f.commands, append([]string{}, args...))
	if args[0] != "--format=json" {
		switch args[0] {
		case "set-sink-volume", "set-source-volume", "set-sink-input-volume":
			if strings.HasSuffix(args[2], "%") {
				f.volume = 50
			}
		case "set-source-mute", "set-sink-mute", "set-sink-input-mute":
			f.mute = args[2] == "1"
		}
		return nil, nil
	}
	if f.bad != "" {
		return []byte(f.bad), nil
	}
	if args[1] == "info" {
		return json.Marshal(map[string]any{"cookie": f.cookie, "default_sink_name": "fixture.output", "default_source_name": "fixture.input"})
	}
	kind := args[2]
	name := "fixture.output"
	if kind == "sources" {
		name = "fixture.input"
	}
	obj := map[string]any{"index": 7, "name": name, "description": "Fixture audio", "mute": f.mute, "volume": map[string]any{"mono": map[string]any{"value": f.volume}}, "properties": map[string]any{"object.serial": f.serial, "application.name": "Fixture application", "application.process.id": "must-not-leak"}}
	return json.Marshal([]any{obj})
}
func TestPulseStructuredTargetsExplicitMuteAndServerRestartIsolation(t *testing.T) {
	f := &pulseFixture{cookie: "server-one", serial: "5", volume: 65536, mute: true}
	p := &Pulse{Run: f.run, epoch: "fixture"}
	ctx := context.Background()
	state, e := p.Snapshot(ctx)
	if e != nil || len(state.Targets) != 3 {
		t.Fatal(state, e)
	}
	if state.DefaultOutput != state.Targets[0].ID || state.DefaultInput != state.Targets[1].ID {
		t.Fatal("defaults")
	}
	raw, _ := json.Marshal(state)
	if strings.Contains(string(raw), "must-not-leak") || strings.Contains(string(raw), "fixture.output") {
		t.Fatal("backend internals exposed")
	}
	stream := state.Targets[2]
	output := state.Targets[0]
	input := state.Targets[1]
	q := Operation{Command: "volume", Volume: ptr(50.0)}
	for _, target := range []Target{output, input, stream} {
		if e = p.Command(ctx, target, q); e != nil {
			t.Fatal(e)
		}
		if !f.mute {
			t.Fatal("volume unmuted audio")
		}
	}
	q.Command = "mute"
	q.Volume = nil
	q.Mute = ptr(false)
	if e = p.Command(ctx, input, q); e != nil || f.mute {
		t.Fatal("explicit input unmute", e)
	}
	last := f.commands[len(f.commands)-1]
	if strings.Join(last, " ") != "set-source-mute fixture.input 0" {
		t.Fatal(last)
	}
	q.Command = "default"
	q.Mute = nil
	for _, target := range []Target{output, input} {
		if e = p.Command(ctx, target, q); e != nil {
			t.Fatal(e)
		}
	}
	if e = p.Command(ctx, stream, q); e != Fault("unsupported") {
		t.Fatal(e)
	}
	f.serial = "6"
	before := len(f.commands)
	q.Command = "mute"
	q.Mute = ptr(true)
	if e = p.Command(ctx, stream, q); e != Fault("target_unavailable") {
		t.Fatal("reused stream index", e)
	}
	for _, args := range f.commands[before:] {
		if args[0] != "--format=json" {
			t.Fatal("stale stream mutated")
		}
	}
	f.serial = "5"
	f.cookie = "restarted"
	if e = p.Command(ctx, stream, q); e != Fault("target_unavailable") {
		t.Fatal("server restart", e)
	}
}
func TestPulseBoundsMalformedOutputAndUnavailableTargets(t *testing.T) {
	f := &pulseFixture{cookie: "server", serial: "1", volume: 131072}
	p := &Pulse{Run: f.run, epoch: "test"}
	state, e := p.Snapshot(context.Background())
	if e != nil || state.Targets[0].Volume != 100 || !state.Targets[0].Amplified {
		t.Fatal(e)
	}
	f.bad = `{`
	if _, e = p.Snapshot(context.Background()); e != Fault("backend_failure") {
		t.Fatal(e)
	}
	f.bad = `{"cookie":""}`
	if _, e = p.Snapshot(context.Background()); e == nil {
		t.Fatal("missing cookie")
	}
	p.Run = func(context.Context, ...string) ([]byte, error) { return nil, errors.New("private backend data") }
	if _, e = p.Snapshot(context.Background()); e == nil {
		t.Fatal("unavailable backend")
	}
	var out boundedBytes
	if _, e = out.Write(make([]byte, 1024*1024+1)); e == nil {
		t.Fatal("unbounded helper output")
	}
	if finite(math.NaN()) || finite(math.Inf(1)) || finite(-1) || finite(101) {
		t.Fatal("unsafe volume")
	}
	for _, name := range []string{"--server=other", "../input", "name with spaces", "/tmp/input"} {
		if safeNative(name) {
			t.Fatal(name)
		}
	}
}
func TestSubprocessHelperDiscardsErrorsAndBoundsOutputAndDeadline(t *testing.T) {
	path := filepath.Join(t.TempDir(), "mock-pactl")
	os.WriteFile(path, []byte("#!/bin/sh\nprintf '%s' 'private-error' >&2\nprintf '%s' 'fixture'\n"), 0700)
	data, e := runHelper(context.Background(), path, "literal;not-shell")
	if e != nil || string(data) != "fixture" {
		t.Fatal(string(data), e)
	}
	os.WriteFile(path, []byte("#!/bin/sh\nwhile :; do printf '%1024s' 'fixture'; done\n"), 0700)
	if _, e = runHelper(context.Background(), path); e == nil {
		t.Fatal("unbounded output")
	}
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if _, e = runHelper(ctx, path); e != Fault("unknown_outcome") {
		t.Fatal("canceled helper", e)
	}
	if _, e = runHelper(context.Background(), path+"-missing"); e != Fault("backend_unavailable") {
		t.Fatal(e)
	}
}
