package actions

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"errors"
	"regexp"
	"sync"
	"time"
)

const Retention = 10 * time.Minute

var RequestID = regexp.MustCompile(`^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$`)

type Fault string

func (f Fault) Error() string { return string(f) }

type Metadata struct {
	ID             string `json:"id"`
	Name           string `json:"name"`
	Description    string `json:"description"`
	Type           string `json:"type"`
	Icon           string `json:"icon,omitempty"`
	Enabled        bool   `json:"enabled"`
	Confirmation   bool   `json:"confirmation"`
	Availability   string `json:"availability"`
	TimeoutSeconds int    `json:"timeoutSeconds"`
}
type Execution struct {
	ID        string `json:"id"`
	RequestID string `json:"requestId"`
	ActionID  string `json:"actionId"`
	State     string `json:"state"`
	Code      string `json:"code,omitempty"`
	CreatedAt int64  `json:"createdAt"`
	UpdatedAt int64  `json:"updatedAt"`
	Client    string `json:"-"`
}
type savedExecution struct {
	Execution Execution `json:"execution"`
	Client    string    `json:"client"`
}
type journal struct {
	Version int              `json:"version"`
	Entries []savedExecution `json:"entries"`
}
type challenge struct {
	Client, Action, Request string
	Hash                    [32]byte
	Expires                 time.Time
}
type Confirmation struct {
	Token     string `json:"token"`
	ExpiresAt int64  `json:"expiresAt"`
}
type budget struct {
	Start time.Time
	Count int
}
type Manager struct {
	Store         Store
	Backend       Backend
	Active        func(string) bool
	Now           func() time.Time
	ctx           context.Context
	mu            sync.Mutex
	entries       map[string]Execution
	confirmations map[[32]byte]challenge
	running       map[string]context.CancelFunc
	perClient     map[string]int
	budgets       map[string]budget
	workers       sync.WaitGroup
}

func New(ctx context.Context, s Store, b Backend, active func(string) bool) (*Manager, error) {
	if _, e := s.Read(); e != nil {
		return nil, e
	}
	m := &Manager{Store: s, Backend: b, Active: active, Now: time.Now, ctx: ctx, entries: map[string]Execution{}, confirmations: map[[32]byte]challenge{}, running: map[string]context.CancelFunc{}, perClient: map[string]int{}, budgets: map[string]budget{}}
	j := journal{Version: 1}
	if e := s.locked(func() error { return s.read("executions.json", &j, true) }); e != nil {
		return nil, e
	}
	if j.Version != 1 || len(j.Entries) > 256 {
		return nil, ErrRegistry
	}
	for _, saved := range j.Entries {
		v := saved.Execution
		v.Client = saved.Client
		if !IDPattern.MatchString(v.ID) || !IDPattern.MatchString(v.Client) || !IDPattern.MatchString(v.ActionID) || !RequestID.MatchString(v.RequestID) || v.CreatedAt <= 0 || v.CreatedAt > time.Now().Add(time.Minute).UnixMilli() {
			return nil, ErrRegistry
		}
		if v.UpdatedAt < v.CreatedAt || v.UpdatedAt > time.Now().Add(time.Minute).UnixMilli() {
			return nil, ErrRegistry
		}
		switch v.Code {
		case "", "agent_restarted", "permission_revoked", "execution_timeout", "execution_interrupted", "execution_failed":
		default:
			return nil, ErrRegistry
		}
		switch v.State {
		case "accepted", "running":
			v.State = "unknown"
			v.Code = "agent_restarted"
		case "completed", "launched", "failed", "timed_out", "canceled", "unknown":
		default:
			return nil, ErrRegistry
		}
		key := key(v.Client, v.RequestID)
		if _, exists := m.entries[key]; exists {
			return nil, ErrRegistry
		}
		m.entries[key] = v
	}
	m.prune()
	return m, nil
}
func key(client, request string) string { return client + ":" + request }
func randomID(n int) string {
	b := make([]byte, n)
	if _, e := rand.Read(b); e != nil {
		panic("system random unavailable")
	}
	return base64.RawURLEncoding.EncodeToString(b)
}
func (m *Manager) permission(client, id string) bool {
	return client != "" && m.Active(client) && m.Store.Allowed(client, id)
}
func (m *Manager) definition(client, id string) (Definition, error) {
	if !IDPattern.MatchString(id) {
		return Definition{}, Fault("invalid_request")
	}
	if !m.permission(client, id) {
		return Definition{}, Fault("action_unauthorized")
	}
	r, e := m.Store.Read()
	if e != nil {
		return Definition{}, Fault("action_unavailable")
	}
	for _, d := range r.Actions {
		if d.ID == id {
			if !d.Enabled {
				return d, Fault("action_disabled")
			}
			if m.Backend.Availability(m.ctx, d) != "available" {
				return d, Fault("action_unavailable")
			}
			return d, nil
		}
	}
	return Definition{}, Fault("action_unavailable")
}
func (m *Manager) Discover(client string) ([]Metadata, error) {
	if client == "" || !m.Active(client) {
		return nil, Fault("action_unauthorized")
	}
	r, e := m.Store.Read()
	if e != nil {
		return nil, Fault("action_unavailable")
	}
	grants := map[string]bool{}
	for _, id := range r.Grants[client] {
		grants[id] = true
	}
	if len(grants) == 0 {
		return nil, Fault("action_unauthorized")
	}
	out := []Metadata{}
	discoveryContext, cancel := context.WithTimeout(m.ctx, 2*time.Second)
	defer cancel()
	for _, d := range r.Actions {
		if !grants[d.ID] {
			continue
		}
		availability := "disabled"
		if d.Enabled {
			availability = m.Backend.Availability(discoveryContext, d)
		}
		out = append(out, Metadata{d.ID, d.Name, d.Description, d.Type, d.Icon, d.Enabled, d.Confirmation, availability, d.TimeoutSeconds})
	}
	return out, nil
}
func (m *Manager) prune() {
	now := m.Now()
	for k, v := range m.entries {
		if now.Sub(time.UnixMilli(v.CreatedAt)) >= Retention && v.State != "accepted" && v.State != "running" {
			delete(m.entries, k)
		}
	}
	for hash, c := range m.confirmations {
		if !c.Expires.After(now) {
			delete(m.confirmations, hash)
		}
	}
	for k, b := range m.budgets {
		if now.Sub(b.Start) >= time.Minute {
			delete(m.budgets, k)
		}
	}
}
func (m *Manager) persist() error {
	j := journal{Version: 1, Entries: []savedExecution{}}
	for _, v := range m.entries {
		j.Entries = append(j.Entries, savedExecution{v, v.Client})
	}
	return m.Store.locked(func() error { return m.Store.write("executions.json", j) })
}
func (m *Manager) rate(client string) bool {
	now := m.Now()
	for _, k := range []string{"*", client} {
		b := m.budgets[k]
		limit := 10
		if k == "*" {
			limit = 60
		}
		if now.Sub(b.Start) < time.Minute && b.Count >= limit {
			return false
		}
	}
	for _, k := range []string{"*", client} {
		b := m.budgets[k]
		if now.Sub(b.Start) >= time.Minute {
			b = budget{Start: now}
		}
		b.Count++
		m.budgets[k] = b
	}
	return true
}
func (m *Manager) Confirm(client, id, request string) (Confirmation, error) {
	if !RequestID.MatchString(request) {
		return Confirmation{}, Fault("invalid_request")
	}
	d, e := m.definition(client, id)
	if e != nil {
		return Confirmation{}, e
	}
	if !d.Confirmation {
		return Confirmation{}, Fault("confirmation_not_required")
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	m.prune()
	if len(m.confirmations) >= 64 || !m.rate(client) {
		return Confirmation{}, Fault("action_limited")
	}
	token := randomID(32)
	hash := sha256.Sum256([]byte(token))
	expiry := m.Now().Add(30 * time.Second)
	m.confirmations[hash] = challenge{client, id, request, hash, expiry}
	return Confirmation{token, expiry.UnixMilli()}, nil
}
func (m *Manager) Execute(client, id, request, confirmation string) (Execution, error) {
	if !RequestID.MatchString(request) || len(confirmation) > 43 {
		return Execution{}, Fault("invalid_request")
	}
	// Revocation is checked even for idempotent duplicates.
	if !m.permission(client, id) {
		return Execution{}, Fault("action_unauthorized")
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	m.prune()
	k := key(client, request)
	if old, ok := m.entries[k]; ok {
		if old.ActionID != id {
			return Execution{}, Fault("request_conflict")
		}
		return old, nil
	}
	d, e := m.definition(client, id)
	if e != nil {
		return Execution{}, e
	}
	if len(m.entries) >= 256 || len(m.running) >= 4 || m.perClient[client] >= 1 {
		return Execution{}, Fault("action_busy")
	}
	if d.Confirmation {
		hash := sha256.Sum256([]byte(confirmation))
		c, ok := m.confirmations[hash]
		if !ok || c.Client != client || c.Action != id || c.Request != request || !c.Expires.After(m.Now()) || subtle.ConstantTimeCompare(hash[:], c.Hash[:]) != 1 {
			return Execution{}, Fault("confirmation_required")
		}
	}
	if !m.rate(client) {
		return Execution{}, Fault("action_limited")
	}
	now := m.Now().UnixMilli()
	v := Execution{randomID(16), request, id, "accepted", "", now, now, client}
	m.entries[k] = v
	if m.persist() != nil {
		delete(m.entries, k)
		return Execution{}, Fault("action_unavailable")
	}
	if d.Confirmation {
		delete(m.confirmations, sha256.Sum256([]byte(confirmation)))
	}
	ctx, cancel := context.WithTimeout(m.ctx, time.Duration(d.TimeoutSeconds)*time.Second)
	m.running[k] = cancel
	m.perClient[client]++
	m.workers.Add(1)
	go m.run(ctx, cancel, k, d, v)
	return v, nil
}
func (m *Manager) run(ctx context.Context, cancel context.CancelFunc, k string, d Definition, v Execution) {
	defer m.workers.Done()
	defer cancel()
	set := func(state, code string) {
		m.mu.Lock()
		v.State = state
		v.Code = code
		v.UpdatedAt = m.Now().UnixMilli()
		m.entries[k] = v
		if state != "running" && state != "accepted" {
			delete(m.running, k)
			m.perClient[v.Client]--
		}
		_ = m.persist()
		m.mu.Unlock()
	}
	if !m.permission(v.Client, d.ID) || !m.enabled(d.ID) {
		set("canceled", "permission_revoked")
	} else {
		set("running", "")
		done := make(chan struct{})
		go func() {
			defer close(done)
			tick := time.NewTicker(250 * time.Millisecond)
			defer tick.Stop()
			for {
				select {
				case <-ctx.Done():
					return
				case <-tick.C:
					if !m.permission(v.Client, d.ID) || !m.enabled(d.ID) {
						cancel()
						return
					}
				}
			}
		}()
		state, err := m.Backend.Run(ctx, d)
		code := ""
		if errors.Is(ctx.Err(), context.DeadlineExceeded) {
			state = "timed_out"
			code = "execution_timeout"
		} else if ctx.Err() != nil {
			state = "canceled"
			code = "execution_interrupted"
		} else if err != nil {
			state = "failed"
			code = "execution_failed"
		}
		cancel()
		<-done
		set(state, code)
	}
}
func (m *Manager) Status(client, id string) (Execution, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.prune()
	for _, v := range m.entries {
		if v.ID == id {
			if v.Client != client || !m.permission(client, v.ActionID) {
				return Execution{}, Fault("action_unauthorized")
			}
			return v, nil
		}
	}
	return Execution{}, Fault("execution_unknown")
}
func (m *Manager) Close() {
	m.mu.Lock()
	for _, cancel := range m.running {
		cancel()
	}
	m.mu.Unlock()
	m.workers.Wait()
}

func (m *Manager) enabled(id string) bool {
	r, e := m.Store.Read()
	if e != nil {
		return false
	}
	for _, d := range r.Actions {
		if d.ID == id {
			return d.Enabled
		}
	}
	return false
}
