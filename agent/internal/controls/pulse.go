package controls

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"math"
	"os/exec"
	"strconv"
	"strings"
	"time"
)

type Runner func(context.Context, ...string) ([]byte, error)
type Pulse struct {
	Run   Runner
	epoch string
}

func NewPulse() *Pulse {
	b := make([]byte, 16)
	_, _ = rand.Read(b)
	return &Pulse{Run: runPactl, epoch: hex.EncodeToString(b)}
}

type boundedBytes struct{ bytes []byte }

func (b *boundedBytes) Write(p []byte) (int, error) {
	if len(b.bytes)+len(p) > 1024*1024 {
		return 0, errors.New("output limit")
	}
	b.bytes = append(b.bytes, p...)
	return len(p), nil
}
func runPactl(ctx context.Context, args ...string) ([]byte, error) {
	return runHelper(ctx, "/usr/bin/pactl", args...)
}
func runHelper(ctx context.Context, path string, args ...string) ([]byte, error) {
	ctx, cancel := context.WithTimeout(ctx, 1500*time.Millisecond)
	defer cancel()
	// A fixed installation path; no shell, PATH lookup, arbitrary tool or remote argv.
	cmd := exec.CommandContext(ctx, path, args...)
	var out boundedBytes
	cmd.Stdout = &out
	cmd.Stderr = io.Discard
	cmd.WaitDelay = 100 * time.Millisecond
	if e := cmd.Run(); e != nil {
		if ctx.Err() != nil {
			return nil, Fault("unknown_outcome")
		}
		return nil, Fault("backend_unavailable")
	}
	return out.bytes, nil
}

type pulseInfo struct {
	DefaultOutput string `json:"default_sink_name"`
	DefaultInput  string `json:"default_source_name"`
	Cookie        string `json:"cookie"`
}
type pulseObject struct {
	Index       uint32 `json:"index"`
	Name        string `json:"name"`
	Description string `json:"description"`
	Mute        *bool  `json:"mute"`
	Volume      map[string]struct {
		Value *float64 `json:"value"`
	} `json:"volume"`
	Properties map[string]any `json:"properties"`
}

func property(p map[string]any, key string) string {
	switch v := p[key].(type) {
	case string:
		return v
	case float64:
		if math.IsNaN(v) || math.IsInf(v, 0) {
			return ""
		}
		return strconv.FormatFloat(v, 'f', -1, 64)
	}
	return ""
}
func (p *Pulse) Snapshot(ctx context.Context) (AudioState, error) {
	state := AudioState{Targets: []Target{}}
	raw, e := p.Run(ctx, "--format=json", "info")
	if e != nil {
		return state, e
	}
	var info pulseInfo
	if json.Unmarshal(raw, &info) != nil || info.Cookie == "" || len(info.Cookie) > 128 {
		return state, Fault("backend_failure")
	}
	for _, group := range []struct {
		kind, list string
		max        int
	}{{"output", "sinks", 16}, {"input", "sources", 16}, {"stream", "sink-inputs", 32}} {
		raw, e = p.Run(ctx, "--format=json", "list", group.list)
		if e != nil {
			return state, e
		}
		var objects []pulseObject
		if len(raw) > 1024*1024 || json.Unmarshal(raw, &objects) != nil || len(objects) > 256 {
			return state, Fault("backend_failure")
		}
		count := 0
		for _, obj := range objects {
			if count >= group.max {
				break
			}
			if len(state.Targets) >= 64 {
				break
			}
			if group.kind == "input" && (strings.HasSuffix(obj.Name, ".monitor") || property(obj.Properties, "media.class") == "Audio/Sink") {
				continue
			}
			if obj.Mute == nil || len(obj.Volume) == 0 || len(obj.Volume) > 32 {
				continue
			}
			volume := 0.0
			valid := true
			for _, channel := range obj.Volume {
				if channel.Value == nil || math.IsNaN(*channel.Value) || math.IsInf(*channel.Value, 0) || *channel.Value < 0 || *channel.Value > 65536*16 {
					valid = false
					break
				}
				volume = math.Max(volume, *channel.Value/65536*100)
			}
			if !valid {
				continue
			}
			t := Target{Kind: group.kind, Name: text(obj.Description, 128), Volume: math.Min(100, volume), Amplified: volume > 100, Mute: *obj.Mute, serial: property(obj.Properties, "object.serial")}
			if group.kind == "stream" {
				// No serial means this backend cannot safely identify a runtime stream.
				if t.serial == "" || len(t.serial) > 64 {
					continue
				}
				t.native = strconv.FormatUint(uint64(obj.Index), 10)
				t.ID = opaque("s.", p.epoch+info.Cookie+":"+t.serial+":"+t.native)
				t.Name = text(property(obj.Properties, "application.name"), 128)
				if t.Name == "" {
					t.Name = "Application stream"
				}
			} else {
				if !safeNative(obj.Name) {
					continue
				}
				t.native = obj.Name
				t.ID = opaque("d.", group.kind+":"+obj.Name)
				if t.Name == "" {
					t.Name = "Audio device"
				}
				if group.kind == "output" && obj.Name == info.DefaultOutput {
					state.DefaultOutput = t.ID
				}
				if group.kind == "input" && obj.Name == info.DefaultInput {
					state.DefaultInput = t.ID
				}
			}
			state.Targets = append(state.Targets, t)
			count++
		}
	}
	return state, nil
}
func (p *Pulse) Command(ctx context.Context, target Target, q Operation) error {
	current, e := p.Snapshot(ctx)
	if e != nil {
		return e
	}
	found := false
	for _, t := range current.Targets {
		if t.ID == target.ID && t.native == target.native && t.serial == target.serial {
			found = true
			break
		}
	}
	if !found {
		return Fault("target_unavailable")
	}
	kind := map[string]string{"output": "sink", "input": "source", "stream": "sink-input"}[target.Kind]
	if kind == "" {
		return Fault("unsupported")
	}
	var args []string
	switch q.Command {
	case "volume":
		args = []string{"set-" + kind + "-volume", target.native, strconv.FormatFloat(*q.Volume, 'f', 4, 64) + "%"}
	case "mute":
		value := "0"
		if *q.Mute {
			value = "1"
		}
		args = []string{"set-" + kind + "-mute", target.native, value}
	case "default":
		if target.Kind == "stream" {
			return Fault("unsupported")
		}
		args = []string{"set-default-" + kind, target.native}
	default:
		return Fault("unsupported")
	}
	_, e = p.Run(ctx, args...)
	if e != nil {
		return Fault("unknown_outcome")
	}
	return nil
}
