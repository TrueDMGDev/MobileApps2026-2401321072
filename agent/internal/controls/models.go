// Package controls exposes structured media/audio capabilities, not remote commands.
package controls

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/actions"
	"math"
	"regexp"
	"strings"
)

type Fault string

func (f Fault) Error() string { return string(f) }

var ID = regexp.MustCompile(`^[A-Za-z0-9_.-]{1,64}$`)

func opaque(prefix, value string) string {
	h := sha256.Sum256([]byte(value))
	return prefix + hex.EncodeToString(h[:16])
}
func text(value string, max int) string {
	if !actions.Text(value, max, true) {
		return ""
	}
	return value
}
func finite(v float64) bool { return !math.IsNaN(v) && !math.IsInf(v, 0) && v >= 0 && v <= 100 }

type Player struct {
	ID                           string   `json:"id"`
	Instance                     string   `json:"instance"`
	Name                         string   `json:"name"`
	Playback                     string   `json:"playback"`
	Title                        string   `json:"title"`
	Artist                       string   `json:"artist"`
	Album                        string   `json:"album"`
	TrackID                      string   `json:"trackId"`
	DurationMS                   *int64   `json:"durationMs"`
	PositionMS                   *int64   `json:"positionMs"`
	Controls                     []string `json:"controls"`
	Shuffle                      *bool    `json:"shuffle"`
	Repeat                       *string  `json:"repeat"`
	Volume                       *float64 `json:"volume"`
	Artwork                      string   `json:"artwork,omitempty"`
	owner, bus, track, artSource string
}
type Target struct {
	ID        string   `json:"id"`
	Kind      string   `json:"kind"`
	Name      string   `json:"name"`
	Volume    float64  `json:"volume"`
	Mute      bool     `json:"mute"`
	Amplified bool     `json:"amplified"`
	Controls  []string `json:"controls"`
	native    string
	serial    string
}
type AudioState struct {
	Targets       []Target `json:"targets"`
	DefaultOutput string   `json:"defaultOutput"`
	DefaultInput  string   `json:"defaultInput"`
}
type MediaState struct {
	Players []Player `json:"players"`
	Active  string   `json:"active"`
}
type Operation struct {
	RequestID  string   `json:"requestId"`
	Target     string   `json:"target"`
	Instance   string   `json:"instance,omitempty"`
	Command    string   `json:"command"`
	TrackID    string   `json:"trackId,omitempty"`
	PositionMS *int64   `json:"positionMs,omitempty"`
	Volume     *float64 `json:"volume,omitempty"`
	Mute       *bool    `json:"mute,omitempty"`
	Shuffle    *bool    `json:"shuffle,omitempty"`
	Repeat     *string  `json:"repeat,omitempty"`
}

func (q Operation) Validate(domain string) error {
	if !actions.RequestID.MatchString(q.RequestID) || !ID.MatchString(q.Target) {
		return Fault("invalid_request")
	}
	fields := 0
	if q.Volume != nil {
		fields++
		if !finite(*q.Volume) {
			return Fault("invalid_request")
		}
	}
	if q.Mute != nil {
		fields++
	}
	if q.Shuffle != nil {
		fields++
	}
	if q.Repeat != nil {
		fields++
		if *q.Repeat != "None" && *q.Repeat != "Track" && *q.Repeat != "Playlist" {
			return Fault("invalid_request")
		}
	}
	if q.PositionMS != nil {
		fields++
		if *q.PositionMS < 0 || *q.PositionMS > 7*24*3600*1000 {
			return Fault("invalid_request")
		}
	}
	if domain == "media" {
		if !ID.MatchString(q.Instance) {
			return Fault("invalid_request")
		}
		switch q.Command {
		case "play", "pause", "play_pause", "stop", "next", "previous":
			if fields != 0 || q.TrackID != "" {
				return Fault("invalid_request")
			}
		case "seek":
			if fields != 1 || q.PositionMS == nil || !ID.MatchString(q.TrackID) {
				return Fault("invalid_request")
			}
		case "shuffle":
			if fields != 1 || q.Shuffle == nil || q.TrackID != "" {
				return Fault("invalid_request")
			}
		case "repeat":
			if fields != 1 || q.Repeat == nil || q.TrackID != "" {
				return Fault("invalid_request")
			}
		case "volume":
			if fields != 1 || q.Volume == nil || q.TrackID != "" {
				return Fault("invalid_request")
			}
		default:
			return Fault("invalid_request")
		}
	} else if domain == "audio" {
		if q.Instance != "" || q.TrackID != "" {
			return Fault("invalid_request")
		}
		switch q.Command {
		case "volume":
			if fields != 1 || q.Volume == nil {
				return Fault("invalid_request")
			}
		case "mute":
			if fields != 1 || q.Mute == nil {
				return Fault("invalid_request")
			}
		case "default":
			if fields != 0 {
				return Fault("invalid_request")
			}
		default:
			return Fault("invalid_request")
		}
	} else {
		return Fault("invalid_request")
	}
	return nil
}
func supports(p Player, command string) bool {
	for _, c := range p.Controls {
		if c == command {
			return true
		}
	}
	return false
}
func permission(domain string, q Operation, target Target) string {
	if domain == "media" {
		return "media.control"
	}
	if q.Command == "default" {
		return "audio.defaults"
	}
	switch target.Kind {
	case "output":
		return "audio.output"
	case "input":
		return "audio.input"
	case "stream":
		return "audio.stream"
	}
	return ""
}
func automatic(players []Player, previous string) string {
	for _, p := range players {
		if p.ID == previous && p.Playback == "Playing" {
			return p.ID
		}
	}
	for _, p := range players {
		if p.Playback == "Playing" {
			return p.ID
		}
	}
	for _, p := range players {
		if p.ID == previous {
			return p.ID
		}
	}
	if len(players) > 0 {
		return players[0].ID
	}
	return ""
}

type MediaProvider interface {
	Snapshot(context.Context) ([]Player, error)
	Command(context.Context, Player, Operation) error
	Close() error
}
type AudioProvider interface {
	Snapshot(context.Context) (AudioState, error)
	Command(context.Context, Target, Operation) error
}

func safeNative(s string) bool {
	return len(s) <= 200 && regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9_.:-]*$`).MatchString(s) && !strings.Contains(s, "..")
}
