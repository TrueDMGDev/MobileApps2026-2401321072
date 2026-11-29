package broker

import (
	"context"
	"crypto/subtle"
	"encoding/json"
	"errors"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/protocol"
	"github.com/coder/websocket"
	"io"
	"net"
	"net/http"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

type agent struct {
	conn   *websocket.Conn
	opens  chan protocol.Open
	ctx    context.Context
	cancel context.CancelFunc
	hash   string
}
type session struct {
	route, token string
	expires      time.Time
	agent        chan *websocket.Conn
	claimed      bool
	ctx          context.Context
	cancel       context.CancelFunc
}
type rate struct {
	at    time.Time
	count int
}
type Server struct {
	config   Config
	mu       sync.Mutex
	agents   map[string]*agent
	sessions map[string]*session
	rates    map[string]rate
	ctx      context.Context
	cancel   context.CancelFunc
	wg       sync.WaitGroup
	bytes    atomic.Int64
	ready    atomic.Bool
}
type Stats struct {
	Agents         int
	Sessions       int
	ForwardedBytes int64
}

func New(ctx context.Context, c Config) (*Server, error) {
	if e := c.Validate(); e != nil {
		return nil, e
	}
	if _, e := LoadRegistry(c.Registry, c.MaxRegistrations); e != nil {
		return nil, e
	}
	ctx, cancel := context.WithCancel(ctx)
	s := &Server{config: c, agents: map[string]*agent{}, sessions: map[string]*session{}, rates: map[string]rate{}, ctx: ctx, cancel: cancel}
	s.ready.Store(true)
	s.wg.Add(1)
	go s.revalidate()
	return s, nil
}
func (s *Server) Stats() Stats {
	s.mu.Lock()
	defer s.mu.Unlock()
	return Stats{len(s.agents), len(s.sessions), s.bytes.Load()}
}
func (s *Server) Close() {
	s.cancel()
	s.mu.Lock()
	for _, a := range s.agents {
		a.cancel()
		if a.conn != nil {
			a.conn.CloseNow()
		}
	}
	for _, v := range s.sessions {
		v.cancel()
	}
	s.mu.Unlock()
	s.wg.Wait()
}
func (s *Server) revalidate() {
	defer s.wg.Done()
	t := time.NewTicker(time.Second)
	defer t.Stop()
	for {
		select {
		case <-s.ctx.Done():
			return
		case <-t.C:
			r, e := LoadRegistry(s.config.Registry, s.config.MaxRegistrations)
			s.ready.Store(e == nil)
			valid := map[string]string{}
			if e == nil {
				for _, v := range r.Entries {
					valid[v.Route] = v.AgentHash
				}
			}
			s.mu.Lock()
			for id, a := range s.agents {
				if valid[id] != a.hash {
					a.cancel()
					if a.conn != nil {
						a.conn.CloseNow()
					}
				}
			}
			s.mu.Unlock()
		}
	}
}
func (s *Server) allowed(key string) bool {
	now := time.Now()
	s.mu.Lock()
	defer s.mu.Unlock()
	if len(s.rates) >= 2048 {
		for k, v := range s.rates {
			if now.Sub(v.at) > time.Minute {
				delete(s.rates, k)
			}
		}
	}
	v := s.rates[key]
	if now.Sub(v.at) > time.Minute {
		v = rate{at: now}
	}
	if v.count >= s.config.RequestsPerMinute || (v.count == 0 && len(s.rates) >= 2048) {
		return false
	}
	v.count++
	s.rates[key] = v
	return true
}
func (s *Server) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	if r.URL.Path == protocol.RedeemPath {
		s.redeemHTTP(w, r)
		return
	}
	if r.Method != "GET" || r.URL.RawQuery != "" {
		http.Error(w, "rejected", 400)
		return
	}
	if r.URL.Path == "/healthz" {
		w.WriteHeader(200)
		io.WriteString(w, "ok\n")
		return
	}
	if r.URL.Path == "/readyz" {
		if !s.ready.Load() {
			w.WriteHeader(503)
		} else {
			w.WriteHeader(200)
		}
		return
	}
	host, _, _ := net.SplitHostPort(r.RemoteAddr)
	if !s.allowed("ip:" + host) {
		w.WriteHeader(429)
		return
	}
	p := strings.Split(strings.Trim(r.URL.Path, "/"), "/")
	if len(p) < 5 || p[0] != "relay" || p[1] != "v1" || p[2] != "routes" || !protocol.Route(p[3]) {
		w.WriteHeader(404)
		return
	}
	route := p[3]
	registry, e := LoadRegistry(s.config.Registry, s.config.MaxRegistrations)
	if e != nil {
		w.WriteHeader(503)
		return
	}
	var entry *Entry
	for _, v := range registry.Entries {
		if v.Route == route {
			entry = &v
			break
		}
	}
	if entry == nil {
		w.WriteHeader(403)
		return
	}
	authorization := r.Header.Get("Authorization")
	token := strings.TrimPrefix(authorization, "Bearer ")
	if !strings.HasPrefix(authorization, "Bearer ") || len(r.Header.Values("Authorization")) != 1 || !protocol.Token(token) {
		w.WriteHeader(403)
		return
	}
	switch {
	case len(p) == 5 && p[4] == "agent":
		if !authorized(token, entry.AgentHash) {
			w.WriteHeader(403)
			return
		}
		s.control(w, r, *entry)
	case len(p) == 5 && p[4] == "client":
		if !authorized(token, entry.AdmissionHash) {
			w.WriteHeader(403)
			return
		}
		if !s.allowed("route:" + route) {
			w.WriteHeader(429)
			return
		}
		s.client(w, r, route)
	case len(p) == 7 && p[4] == "sessions" && protocol.Route(p[5]) && p[6] == "agent":
		s.attach(w, r, route, p[5], token)
	default:
		w.WriteHeader(404)
	}
}
func accept(w http.ResponseWriter, r *http.Request) (*websocket.Conn, error) {
	c, e := websocket.Accept(w, r, &websocket.AcceptOptions{CompressionMode: websocket.CompressionDisabled})
	if e == nil {
		c.SetReadLimit(protocol.MaxMessage)
	}
	return c, e
}
func (s *Server) control(w http.ResponseWriter, r *http.Request, entry Entry) {
	s.mu.Lock()
	if s.ctx.Err() != nil || s.agents[entry.Route] != nil || len(s.agents) >= s.config.MaxAgents {
		s.mu.Unlock()
		w.WriteHeader(409)
		return
	}
	// Reserve the registration while upgrading. Upgrade has bounded server header/write timeouts.
	ctx, cancel := context.WithCancel(s.ctx)
	a := &agent{opens: make(chan protocol.Open, s.config.PerRoute), ctx: ctx, cancel: cancel, hash: entry.AgentHash}
	s.agents[entry.Route] = a
	s.wg.Add(1)
	s.mu.Unlock()
	defer s.wg.Done()
	defer cancel()
	defer func() {
		s.mu.Lock()
		if s.agents[entry.Route] == a {
			delete(s.agents, entry.Route)
		}
		for _, v := range s.sessions {
			if v.route == entry.Route {
				v.cancel()
			}
		}
		s.mu.Unlock()
	}()
	c, e := accept(w, r)
	if e != nil {
		return
	}
	s.mu.Lock()
	a.conn = c
	s.mu.Unlock()
	defer c.CloseNow()
	ctx = c.CloseRead(ctx)
	go heartbeat(ctx, c, cancel)
	for {
		select {
		case <-ctx.Done():
			return
		case o := <-a.opens:
			b, _ := json.Marshal(o)
			writeCtx, end := context.WithTimeout(ctx, 5*time.Second)
			e = c.Write(writeCtx, websocket.MessageText, b)
			end()
			if e != nil {
				return
			}
		}
	}
}
func (s *Server) client(w http.ResponseWriter, r *http.Request, route string) {
	s.mu.Lock()
	a := s.agents[route]
	if a == nil || a.conn == nil || a.ctx.Err() != nil {
		s.mu.Unlock()
		w.WriteHeader(503)
		return
	}
	n := 0
	for _, v := range s.sessions {
		if v.route == route {
			n++
		}
	}
	if len(s.sessions) >= s.config.MaxSessions || n >= s.config.PerRoute || s.ctx.Err() != nil {
		s.mu.Unlock()
		w.WriteHeader(429)
		return
	}
	ctx, cancel := context.WithCancel(s.ctx)
	id := protocol.Random(16)
	v := &session{route: route, token: protocol.Random(32), expires: time.Now().Add(time.Duration(s.config.PendingSeconds) * time.Second), agent: make(chan *websocket.Conn, 1), ctx: ctx, cancel: cancel}
	s.sessions[id] = v
	s.wg.Add(1)
	s.mu.Unlock()
	defer s.wg.Done()
	defer cancel()
	defer func() {
		s.mu.Lock()
		delete(s.sessions, id)
		s.mu.Unlock()
		select {
		case c := <-v.agent:
			c.CloseNow()
		default:
		}
	}()
	o := protocol.Open{Version: 1, Type: "open", Session: id, Token: v.token, ExpiresAt: v.expires.UnixMilli()}
	select {
	case a.opens <- o:
	case <-a.ctx.Done():
		w.WriteHeader(503)
		return
	default:
		w.WriteHeader(429)
		return
	}
	timer := time.NewTimer(time.Until(v.expires))
	defer timer.Stop()
	var ac *websocket.Conn
	select {
	case ac = <-v.agent:
	case <-timer.C:
		w.WriteHeader(504)
		return
	case <-ctx.Done():
		w.WriteHeader(503)
		return
	case <-r.Context().Done():
		return
	}
	defer ac.CloseNow()
	cc, e := accept(w, r)
	if e != nil {
		return
	}
	defer cc.CloseNow()
	go heartbeat(ctx, ac, cancel)
	go heartbeat(ctx, cc, cancel)
	var group sync.WaitGroup
	group.Add(2)
	for _, pair := range [][2]*websocket.Conn{{ac, cc}, {cc, ac}} {
		go func() { defer group.Done(); defer cancel(); _ = s.forward(ctx, pair[0], pair[1]) }()
	}
	<-ctx.Done()
	ac.CloseNow()
	cc.CloseNow()
	group.Wait()
}
func (s *Server) attach(w http.ResponseWriter, r *http.Request, route, id, token string) {
	s.mu.Lock()
	v := s.sessions[id]
	if v == nil || v.route != route || v.claimed || time.Now().After(v.expires) || v.ctx.Err() != nil || subtle.ConstantTimeCompare([]byte(token), []byte(v.token)) != 1 {
		s.mu.Unlock()
		w.WriteHeader(403)
		return
	}
	v.claimed = true
	s.mu.Unlock()
	c, e := accept(w, r)
	if e != nil {
		v.cancel()
		return
	}
	defer c.CloseNow()
	select {
	case v.agent <- c:
	case <-v.ctx.Done():
		return
	}
	select {
	case <-v.ctx.Done():
	case <-r.Context().Done():
		v.cancel()
	}
}
func (s *Server) forward(ctx context.Context, src, dst *websocket.Conn) error {
	b := make([]byte, protocol.MaxMessage+1)
	next := time.Now()
	for {
		readCtx, end := context.WithTimeout(ctx, time.Duration(s.config.IdleSeconds)*time.Second)
		typ, rd, e := src.Reader(readCtx)
		if e != nil {
			end()
			return e
		}
		n, e := io.ReadFull(rd, b)
		end()
		if typ != websocket.MessageBinary || n > protocol.MaxMessage || !(e == io.EOF || e == io.ErrUnexpectedEOF) {
			return errors.New("invalid tunnel frame")
		}
		if n == 0 {
			return errors.New("empty tunnel frame")
		}
		if wait := time.Until(next); wait > 0 {
			t := time.NewTimer(wait)
			select {
			case <-t.C:
			case <-ctx.Done():
				t.Stop()
				return ctx.Err()
			}
		}
		next = time.Now().Add(time.Duration(int64(n) * int64(time.Second) / int64(s.config.BytesPerSecond)))
		writeCtx, done := context.WithTimeout(ctx, 5*time.Second)
		e = dst.Write(writeCtx, websocket.MessageBinary, b[:n])
		done()
		if e != nil {
			return e
		}
		s.bytes.Add(int64(n))
	}
}
func heartbeat(ctx context.Context, c *websocket.Conn, cancel context.CancelFunc) {
	t := time.NewTicker(15 * time.Second)
	defer t.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-t.C:
			p, end := context.WithTimeout(ctx, 5*time.Second)
			e := c.Ping(p)
			end()
			if e != nil {
				cancel()
				return
			}
		}
	}
}
