package controls

import (
	"context"
	"encoding/json"
	"errors"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/actions"
	"sync"
	"time"
)

type Receipt struct {
	RequestID string `json:"requestId"`
	Status    string `json:"status"`
}
type entry struct {
	Client string  `json:"client"`
	Domain string  `json:"domain"`
	Digest string  `json:"digest"`
	At     int64   `json:"at"`
	Result Receipt `json:"result"`
}
type operationFile struct {
	Version int     `json:"version"`
	Entries []entry `json:"entries"`
}
type budget struct {
	at time.Time
	n  int
}
type Service struct {
	Policy        Policy
	MediaProvider MediaProvider
	AudioProvider AudioProvider
	Active        func(string) bool
	mu            sync.Mutex
	mediaMu       sync.Mutex
	audioMu       sync.Mutex
	media         []Player
	mediaAt       time.Time
	selected      map[string]string
	audio         AudioState
	audioAt       time.Time
	entries       []entry
	running       map[string]bool
	rates         map[string]budget
	Art           *ArtCache
	Now           func() time.Time
}

func New(store actions.Store, media MediaProvider, audio AudioProvider, active func(string) bool) (*Service, error) {
	s := &Service{Policy: Policy{store}, MediaProvider: media, AudioProvider: audio, Active: active, selected: map[string]string{}, running: map[string]bool{}, rates: map[string]budget{}, Now: time.Now, Art: NewArtCache()}
	if _, e := s.Policy.Read(); e != nil {
		return nil, e
	}
	f := operationFile{Version: 1, Entries: []entry{}}
	if e := store.PrivateJSON("controls-operations.json", &f, nil); e != nil {
		return nil, e
	}
	if f.Version != 1 || len(f.Entries) > 256 {
		return nil, actions.ErrRegistry
	}
	seen := map[string]bool{}
	for _, v := range f.Entries {
		if !ID.MatchString(v.Client) || !actions.RequestID.MatchString(v.Result.RequestID) || len(v.Digest) != 34 || v.At <= 0 || v.At > time.Now().Add(time.Minute).UnixMilli() || (v.Domain != "media" && v.Domain != "audio") {
			return nil, actions.ErrRegistry
		}
		k := v.Client + v.Result.RequestID
		if seen[k] {
			return nil, actions.ErrRegistry
		}
		seen[k] = true
		switch v.Result.Status {
		case "accepted", "unknown_outcome", "unsupported", "player_unavailable", "target_unavailable", "permission_denied", "backend_failure", "backend_unavailable", "stale_target":
		default:
			return nil, actions.ErrRegistry
		}
	}
	s.entries = f.Entries
	return s, nil
}
func (s *Service) Close() {
	if s.MediaProvider != nil {
		_ = s.MediaProvider.Close()
	}
}
func (s *Service) allowed(client, permission, target string) bool {
	return client != "" && s.Active(client) && s.Policy.Allowed(client, permission, target)
}
func (s *Service) Media(ctx context.Context, client string) (MediaState, error) {
	if client == "" || !s.Active(client) {
		return MediaState{}, Fault("permission_denied")
	}
	f, e := s.Policy.Read()
	if e != nil {
		return MediaState{}, Fault("backend_unavailable")
	}
	read := false
	for _, g := range f.Clients[client] {
		if g.Permission == "media.read" {
			read = true
		}
	}
	if !read {
		return MediaState{}, Fault("permission_denied")
	}
	list, e := s.mediaSnapshot(ctx, false)
	if e != nil {
		return MediaState{}, e
	}
	out := MediaState{Players: []Player{}}
	for _, p := range list {
		if s.allowed(client, "media.read", p.ID) {
			p.Artwork = s.Art.Load(p.artSource)
			if !s.allowed(client, "media.control", p.ID) {
				p.Controls = []string{}
			}
			out.Players = append(out.Players, p)
		}
	}
	s.mu.Lock()
	out.Active = automatic(out.Players, s.selected[client])
	for id := range s.selected {
		if !s.Active(id) {
			delete(s.selected, id)
		}
	}
	if _, known := s.selected[client]; !known && len(s.selected) >= 32 { // Evict only for a new client.
		for id := range s.selected {
			delete(s.selected, id)
			break
		}
	}
	s.selected[client] = out.Active
	s.mu.Unlock()
	return out, nil
}
func (s *Service) Audio(ctx context.Context, client string) (AudioState, error) {
	if !s.allowed(client, "audio.read", "*") { // Target-specific metadata grants are filtered below.
		f, e := s.Policy.Read()
		read := false
		if e == nil && client != "" && s.Active(client) {
			for _, g := range f.Clients[client] {
				if g.Permission == "audio.read" {
					read = true
				}
			}
		}
		if !read {
			return AudioState{}, Fault("permission_denied")
		}
	}
	state, e := s.audioSnapshot(ctx, false)
	if e != nil {
		return AudioState{}, e
	}
	out := AudioState{Targets: []Target{}}
	for _, t := range state.Targets {
		if s.allowed(client, "audio.read", t.ID) {
			t.Controls = []string{}
			capability := permission("audio", Operation{Command: "volume"}, t)
			if s.allowed(client, capability, t.ID) {
				t.Controls = append(t.Controls, "volume", "mute")
			}
			if t.Kind != "stream" && s.allowed(client, "audio.defaults", t.ID) {
				t.Controls = append(t.Controls, "default")
			}
			out.Targets = append(out.Targets, t)
			if state.DefaultOutput == t.ID {
				out.DefaultOutput = t.ID
			}
			if state.DefaultInput == t.ID {
				out.DefaultInput = t.ID
			}
		}
	}
	return out, nil
}
func (s *Service) mediaSnapshot(ctx context.Context, force bool) ([]Player, error) {
	s.mediaMu.Lock()
	defer s.mediaMu.Unlock()
	age := s.Now().Sub(s.mediaAt)
	changed := false
	if source, ok := s.MediaProvider.(interface{ Changed() bool }); ok {
		changed = source.Changed()
	}
	if !force && age < 2*time.Second && (!changed || age < time.Second) {
		return append([]Player{}, s.media...), nil
	}
	if s.MediaProvider == nil {
		return nil, Fault("unsupported")
	}
	list, e := s.MediaProvider.Snapshot(ctx)
	if e != nil {
		s.media = nil
		s.mediaAt = time.Time{}
		return nil, e
	}
	if len(list) > 8 {
		return nil, Fault("backend_failure")
	}
	s.media = list
	s.mediaAt = s.Now()
	return append([]Player{}, list...), nil
}
func (s *Service) audioSnapshot(ctx context.Context, force bool) (AudioState, error) {
	s.audioMu.Lock()
	defer s.audioMu.Unlock()
	if !force && s.Now().Sub(s.audioAt) < 2*time.Second {
		return s.audio, nil
	}
	if s.AudioProvider == nil {
		return AudioState{}, Fault("unsupported")
	}
	state, e := s.AudioProvider.Snapshot(ctx)
	if e != nil {
		s.audio = AudioState{}
		s.audioAt = time.Time{}
		return state, e
	}
	if len(state.Targets) > 64 {
		return AudioState{}, Fault("backend_failure")
	}
	s.audio = state
	s.audioAt = s.Now()
	return state, nil
}
func (s *Service) Command(ctx context.Context, client, domain string, q Operation) (Receipt, error) {
	if e := q.Validate(domain); e != nil {
		return Receipt{}, e
	}
	if client == "" || !s.Active(client) {
		return Receipt{}, Fault("permission_denied")
	}
	ctx, cancel := context.WithTimeout(ctx, 6*time.Second)
	defer cancel()
	var player Player
	var target Target
	// Permission checks precede discovery so unauthorized callers cannot probe targets.
	needed := "media.control"
	read := "media.read"
	if domain == "audio" {
		read = "audio.read"
		f, e := s.Policy.Read()
		if e != nil {
			return Receipt{}, Fault("backend_unavailable")
		}
		possible := false
		for _, g := range f.Clients[client] {
			if (g.Target == "*" || g.Target == q.Target) && (g.Permission == "audio.output" || g.Permission == "audio.stream" || g.Permission == "audio.input" || g.Permission == "audio.defaults") {
				possible = true
			}
		}
		if !possible {
			return Receipt{}, Fault("permission_denied")
		}
	}
	if !s.allowed(client, read, q.Target) || (domain == "media" && !s.allowed(client, needed, q.Target)) {
		return Receipt{}, Fault("permission_denied")
	}
	if domain == "media" {
		players, e := s.mediaSnapshot(ctx, true)
		if e != nil {
			return Receipt{}, e
		}
		found := false
		for _, p := range players {
			if p.ID == q.Target {
				player = p
				found = true
				break
			}
		}
		if !found {
			return Receipt{}, Fault("player_unavailable")
		}
		if q.Instance != player.Instance {
			return Receipt{}, Fault("stale_target")
		}
		if !supports(player, q.Command) {
			return Receipt{}, Fault("unsupported")
		}
		if q.Command == "seek" && (q.TrackID != player.TrackID || player.DurationMS == nil || *q.PositionMS > *player.DurationMS) {
			return Receipt{}, Fault("stale_target")
		}
	} else {
		state, e := s.audioSnapshot(ctx, true)
		if e != nil {
			return Receipt{}, e
		}
		found := false
		for _, t := range state.Targets {
			if t.ID == q.Target {
				target = t
				found = true
				break
			}
		}
		if !found {
			return Receipt{}, Fault("target_unavailable")
		}
		needed = permission(domain, q, target)
		if needed == "" || !s.allowed(client, needed, q.Target) {
			return Receipt{}, Fault("permission_denied")
		}
		if q.Command == "default" && target.Kind == "stream" {
			return Receipt{}, Fault("unsupported")
		}
	}
	raw, _ := json.Marshal(q)
	digest := opaque("q.", domain+string(raw))
	s.mu.Lock()
	now := s.Now()
	retained := []entry{}
	for _, v := range s.entries {
		if now.Sub(time.UnixMilli(v.At)) < actions.Retention || s.running[v.Client] {
			retained = append(retained, v)
		}
	}
	s.entries = retained
	for _, v := range s.entries {
		if v.Client == client && v.Result.RequestID == q.RequestID {
			s.mu.Unlock()
			if v.Domain != domain || v.Digest != digest {
				return Receipt{}, Fault("request_conflict")
			}
			return v.Result, nil
		}
	}
	if len(s.entries) >= 256 || len(s.running) >= 4 || s.running[client] {
		s.mu.Unlock()
		return Receipt{}, Fault("control_busy")
	}
	for _, k := range []string{"*", client} {
		b := s.rates[k]
		limit := 60
		if k == "*" {
			limit = 240
		}
		if now.Sub(b.at) < time.Minute && b.n >= limit {
			s.mu.Unlock()
			return Receipt{}, Fault("control_limited")
		}
	}
	for k, b := range s.rates {
		if now.Sub(b.at) >= time.Minute {
			delete(s.rates, k)
		}
	}
	for _, k := range []string{"*", client} {
		b := s.rates[k]
		if now.Sub(b.at) >= time.Minute {
			b = budget{at: now}
		}
		b.n++
		s.rates[k] = b
	}
	v := entry{client, domain, digest, now.UnixMilli(), Receipt{q.RequestID, "unknown_outcome"}}
	s.entries = append(s.entries, v)
	if e := s.persist(); e != nil {
		s.entries = s.entries[:len(s.entries)-1]
		s.mu.Unlock()
		return Receipt{}, Fault("backend_unavailable")
	}
	s.running[client] = true
	s.mu.Unlock()
	var err error
	// Recheck after journal persistence; an already accepted backend side effect cannot be undone.
	if !s.allowed(client, needed, q.Target) || !s.allowed(client, read, q.Target) {
		err = Fault("permission_denied")
	} else if domain == "media" {
		err = s.MediaProvider.Command(ctx, player, q)
	} else {
		err = s.AudioProvider.Command(ctx, target, q)
	}
	status := "accepted"
	if err != nil {
		status = sanitized(err)
	}
	if ctx.Err() != nil {
		status = "unknown_outcome"
	}
	s.mu.Lock()
	delete(s.running, client)
	for i := range s.entries {
		if s.entries[i].Client == client && s.entries[i].Result.RequestID == q.RequestID {
			s.entries[i].Result.Status = status
			v = s.entries[i]
			break
		}
	}
	if s.persist() != nil {
		v.Result.Status = "unknown_outcome"
	}
	s.mu.Unlock()
	// Invalidate observed state; the next read confirms current state, not causality.
	if domain == "media" {
		s.mediaMu.Lock()
		s.mediaAt = time.Time{}
		s.mediaMu.Unlock()
	} else {
		s.audioMu.Lock()
		s.audioAt = time.Time{}
		s.audioMu.Unlock()
	}
	return v.Result, nil
}
func (s *Service) persist() error {
	f := operationFile{Version: 1}
	return s.Policy.Store.PrivateJSON("controls-operations.json", &f, func() error { f = operationFile{1, s.entries}; return nil })
}
func sanitized(err error) string {
	if errors.Is(err, context.Canceled) || errors.Is(err, context.DeadlineExceeded) {
		return "unknown_outcome"
	}
	var f Fault
	if errors.As(err, &f) {
		switch string(f) {
		case "unsupported", "player_unavailable", "target_unavailable", "permission_denied", "backend_failure", "backend_unavailable", "stale_target", "unknown_outcome":
			return string(f)
		}
	}
	return "backend_failure"
}
