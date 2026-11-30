// Package api exposes authenticated API v1 telemetry and locally authorized controls.
package api

import (
	"context"
	"crypto/tls"
	"encoding/json"
	"errors"
	"io"
	"mime"
	"net"
	"net/http"
	"strings"
	"sync"
	"time"

	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/actions"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/controls"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/provision"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/telemetry"
	"github.com/coder/websocket"
)

type Info struct {
	ID               string          `json:"id"`
	Name             string          `json:"name"`
	Version          string          `json:"version"`
	APIVersion       int             `json:"apiVersion"`
	OS               string          `json:"os"`
	CPUModel         string          `json:"cpuModel"`
	Capabilities     []string        `json:"capabilities"`
	GPUs             []telemetry.GPU `json:"gpus"`
	NetworkInterface string          `json:"networkInterface,omitempty"`
}
type failure struct {
	Count int
	Until time.Time
}
type Server struct {
	OnListening func(string)

	Actions  *actions.Manager
	Controls *controls.Service
	Store    provision.Store
	Hub      *telemetry.Hub
	Info     Info
	Context  context.Context
	mu       sync.Mutex
	failures map[string]failure
	requests chan struct{}
	streams  chan struct{}
	wg       sync.WaitGroup
}

func New(ctx context.Context, s provision.Store, h *telemetry.Hub, info Info) *Server {
	return &Server{Store: s, Hub: h, Info: info, Context: ctx, failures: map[string]failure{}, requests: make(chan struct{}, 32), streams: make(chan struct{}, 8)}
}
func errorJSON(w http.ResponseWriter, status int, code string) {
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(map[string]any{"error": map[string]string{"code": code, "message": strings.ReplaceAll(code, "_", " ")}})
}
func (s *Server) limited(ip string, failed bool) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	now := time.Now()
	for k, v := range s.failures {
		if now.After(v.Until) {
			delete(s.failures, k)
		}
	}
	v := s.failures[ip]
	if v.Count >= 5 {
		return true
	}
	if failed {
		if len(s.failures) >= 128 {
			return true
		}
		v.Count++
		v.Until = now.Add(30 * time.Second)
		s.failures[ip] = v
	}
	return false
}
func (s *Server) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	select {
	case s.requests <- struct{}{}:
		defer func() { <-s.requests }()
	default:
		errorJSON(w, 429, "busy")
		return
	}
	ip, _, _ := net.SplitHostPort(r.RemoteAddr)
	if s.limited(ip, false) {
		w.Header().Set("Retry-After", "30")
		errorJSON(w, 429, "authentication_limited")
		return
	}
	if r.URL.Path == "/api/v1/enroll" {
		s.enroll(w, r, ip)
		return
	}
	auth := r.Header.Get("Authorization")
	token := ""
	if len(auth) < 512 && strings.HasPrefix(auth, "Bearer ") {
		token = strings.TrimPrefix(auth, "Bearer ")
	}
	if !s.Store.Authorized(token) {
		s.limited(ip, true)
		errorJSON(w, 401, "unauthorized")
		return
	}
	if r.Header.Get("Origin") != "" {
		errorJSON(w, 403, "origin_not_allowed")
		return
	}
	if strings.HasPrefix(r.URL.Path, "/api/v1/media") || strings.HasPrefix(r.URL.Path, "/api/v1/audio") {
		s.controlsRequest(w, r, token)
		return
	}
	if strings.HasPrefix(r.URL.Path, "/api/v1/actions") || strings.HasPrefix(r.URL.Path, "/api/v1/executions") {
		s.actionRequest(w, r, token)
		return
	}
	if r.Method != http.MethodGet {
		w.Header().Set("Allow", "GET")
		errorJSON(w, 405, "method_not_allowed")
		return
	}
	if r.URL.RawQuery != "" {
		errorJSON(w, 400, "invalid_query")
		return
	}
	r.Body = http.MaxBytesReader(w, r.Body, 4096)
	body, e := io.ReadAll(r.Body)
	if e != nil || len(body) != 0 {
		errorJSON(w, 400, "invalid_body")
		return
	}
	switch r.URL.Path {
	case "/api/v1/info":
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(s.Info)
	case "/api/v1/telemetry":
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(s.Hub.Latest())
	case "/api/v1/telemetry/stream":
		s.stream(w, r, token)
	default:
		if strings.HasPrefix(r.URL.Path, "/api/") && !strings.HasPrefix(r.URL.Path, "/api/v1/") {
			errorJSON(w, 404, "incompatible_api")
		} else {
			errorJSON(w, 404, "not_found")
		}
	}
}
func (s *Server) stream(w http.ResponseWriter, r *http.Request, token string) {
	select {
	case s.streams <- struct{}{}:
		defer func() { <-s.streams }()
	default:
		errorJSON(w, 429, "stream_limit")
		return
	}
	s.wg.Add(1)
	defer s.wg.Done()
	c, e := websocket.Accept(w, r, &websocket.AcceptOptions{CompressionMode: websocket.CompressionDisabled})
	if e != nil {
		return
	}
	defer c.CloseNow()
	c.SetReadLimit(1024)
	// Keep control-frame reading separate. Close handshakes run in this handler,
	// never inside a CloseRead goroutine that would wait for itself during shutdown.
	ctx, cancel := context.WithCancel(s.Context)
	defer cancel()
	readDone := make(chan error, 1)
	go func() { _, _, err := c.Read(ctx); readDone <- err }()
	samples, unsubscribe := s.Hub.Subscribe()
	defer unsubscribe()
	revocation := time.NewTicker(time.Second)
	defer revocation.Stop()
	ping := time.NewTicker(15 * time.Second)
	defer ping.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case err := <-readDone:
			if err == nil {
				_ = c.Close(websocket.StatusPolicyViolation, "unexpected data message")
			}
			return
		case sample := <-samples:
			if !s.Store.Authorized(token) {
				_ = c.Close(websocket.StatusPolicyViolation, "credential revoked")
				return
			}
			b, e := json.Marshal(sample)
			if e != nil || len(b) > 65536 {
				return
			}
			writeCtx, cancel := context.WithTimeout(ctx, 2*time.Second)
			e = c.Write(writeCtx, websocket.MessageText, b)
			cancel()
			if e != nil {
				return
			}
		case <-revocation.C:
			if !s.Store.Authorized(token) {
				_ = c.Close(websocket.StatusPolicyViolation, "credential revoked")
				return
			}
		case <-ping.C:
			pingCtx, cancel := context.WithTimeout(ctx, 3*time.Second)
			e = c.Ping(pingCtx)
			cancel()
			if e != nil {
				return
			}
		}
	}
}

type limitedListener struct {
	net.Listener
	slots  chan struct{}
	closed chan struct{}
	once   sync.Once
}
type limitedConn struct {
	net.Conn
	release func()
	once    sync.Once
}

func (c *limitedConn) Close() error { err := c.Conn.Close(); c.once.Do(c.release); return err }
func (l *limitedListener) Accept() (net.Conn, error) {
	select {
	case l.slots <- struct{}{}:
	case <-l.closed:
		return nil, net.ErrClosed
	}
	c, e := l.Listener.Accept()
	if e != nil {
		<-l.slots
		return nil, e
	}
	return &limitedConn{Conn: c, release: func() { <-l.slots }}, nil
}
func (l *limitedListener) Close() error {
	l.once.Do(func() { close(l.closed) })
	return l.Listener.Close()
}

// Serve limits accepted sockets as well as handlers; HTTP/2 is disabled to keep connection budgets explicit.
func (s *Server) Serve(ctx context.Context, address, cert, key string) error {
	ctx, cancelServing := context.WithCancel(ctx)
	defer cancelServing()
	ln, e := net.Listen("tcp", address)
	if e != nil {
		return errors.New("cannot listen on configured address; verify that it belongs to this computer and the port is free")
	}
	if s.OnListening != nil {
		s.OnListening(address)
	}
	bounded := &limitedListener{Listener: ln, slots: make(chan struct{}, 16), closed: make(chan struct{})}
	server := &http.Server{Handler: s, ReadHeaderTimeout: 5 * time.Second, ReadTimeout: 10 * time.Second, WriteTimeout: 10 * time.Second, IdleTimeout: 60 * time.Second, MaxHeaderBytes: 8192, TLSConfig: &tls.Config{MinVersion: tls.VersionTLS12}, TLSNextProto: map[string]func(*http.Server, *tls.Conn, http.Handler){}}
	stopped := make(chan struct{})
	go func() {
		defer close(stopped)
		<-ctx.Done()
		shutdown, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		_ = server.Shutdown(shutdown)
		_ = bounded.Close()
	}()
	e = server.ServeTLS(bounded, cert, key)
	if !errors.Is(e, http.ErrServerClosed) {
		_ = bounded.Close()
		return errors.New("HTTPS listener stopped unexpectedly")
	}
	<-stopped
	s.wg.Wait()
	return nil
}

// Only this bounded POST can consume a locally created short-lived session.
func (s *Server) enroll(w http.ResponseWriter, r *http.Request, ip string) {
	if r.Method != http.MethodPost {
		w.Header().Set("Allow", "POST")
		errorJSON(w, 405, "method_not_allowed")
		return
	}
	mediaType, params, mediaErr := mime.ParseMediaType(r.Header.Get("Content-Type"))
	validJSON := mediaErr == nil && mediaType == "application/json" && len(params) <= 1
	for name, value := range params {
		validJSON = validJSON && name == "charset" && strings.EqualFold(value, "utf-8")
	}
	if r.URL.RawQuery != "" || r.Header.Get("Origin") != "" || !validJSON {
		errorJSON(w, 400, "invalid_enrollment")
		return
	}
	r.Body = http.MaxBytesReader(w, r.Body, 2048)
	q, ok := decodeEnrollment(r.Body)
	if !ok {
		s.limited(ip, true)
		errorJSON(w, 400, "invalid_enrollment")
		return
	}
	issued, e := s.Store.Enroll(q, time.Now())
	if e != nil {
		s.limited(ip, true)
		errorJSON(w, 409, "enrollment_rejected")
		return
	}
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(http.StatusCreated)
	_ = json.NewEncoder(w).Encode(issued)
}

func decodeEnrollment(body io.Reader) (provision.EnrollmentRequest, bool) {
	d := json.NewDecoder(body)
	var q provision.EnrollmentRequest
	first, e := d.Token()
	if e != nil || first != json.Delim('{') {
		return q, false
	}
	values := map[string]string{}
	for d.More() {
		key, e := d.Token()
		if e != nil {
			return q, false
		}
		name, ok := key.(string)
		if !ok {
			return q, false
		}
		if _, exists := values[name]; exists {
			return q, false
		}
		switch name {
		case "agentId", "sessionId", "secret", "clientName":
		default:
			return q, false
		}
		var value string
		if d.Decode(&value) != nil {
			return q, false
		}
		values[name] = value
	}
	if end, e := d.Token(); e != nil || end != json.Delim('}') || len(values) != 4 {
		return q, false
	}
	if d.Decode(new(any)) != io.EOF {
		return q, false
	}
	return provision.EnrollmentRequest{AgentID: values["agentId"], SessionID: values["sessionId"], Secret: values["secret"], ClientName: values["clientName"]}, true
}
