// Package connector implements agent-initiated relay connections to a fixed local API listener.
package connector

import (
	"context"
	"crypto/tls"
	"errors"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/protocol"
	"github.com/coder/websocket"
	"io"
	"math/rand/v2"
	"net"
	"net/http"
	"sync"
	"time"
)

var ErrRegistrationRejected = errors.New("relay registration rejected")

type Connector struct {
	Registration protocol.Registration
	Destination  string
	Allowed      []string
	Client       *http.Client
	Status       func(string)
}

func (c Connector) Validate() error {
	if e := c.Registration.Validate(); e != nil {
		return e
	}
	host, _, e := net.SplitHostPort(c.Destination)
	if e != nil || net.ParseIP(host) == nil || net.ParseIP(host).IsUnspecified() {
		return errors.New("concrete local API destination required")
	}
	for _, a := range c.Allowed {
		if a == c.Destination {
			return nil
		}
	}
	return errors.New("destination is not a configured Deckline API listener")
}
func (c Connector) Run(ctx context.Context) error {
	if e := c.Validate(); e != nil {
		return e
	}
	if c.Client == nil {
		c.Client = &http.Client{Transport: &http.Transport{Proxy: http.ProxyFromEnvironment, DialContext: (&net.Dialer{Timeout: 5 * time.Second}).DialContext, TLSClientConfig: &tls.Config{MinVersion: tls.VersionTLS12}, TLSHandshakeTimeout: 5 * time.Second, ResponseHeaderTimeout: 8 * time.Second, MaxResponseHeaderBytes: 8192, MaxIdleConns: 2, MaxIdleConnsPerHost: 2, MaxConnsPerHost: 10}}
		defer c.Client.CloseIdleConnections()
	}
	// Registration capabilities must never follow a relay redirect, including
	// redirects to a sibling host that net/http might otherwise trust.
	copyClient := *c.Client
	copyClient.CheckRedirect = func(*http.Request, []*http.Request) error { return errors.New("relay redirects are prohibited") }
	c.Client = &copyClient
	attempt := 0
	for ctx.Err() == nil {
		c.status("connecting")
		start := time.Now()
		err := c.connect(ctx)
		if errors.Is(err, ErrRegistrationRejected) {
			c.status("registration rejected")
		}
		if ctx.Err() != nil {
			break
		}
		if !errors.Is(err, ErrRegistrationRejected) {
			c.status("unavailable")
		}
		if time.Since(start) > time.Minute {
			attempt = 0
		}
		d := time.Second * time.Duration(1<<min(attempt, 5))
		attempt++
		d = time.Duration(float64(d) * (0.8 + rand.Float64()*0.4))
		t := time.NewTimer(d)
		select {
		case <-ctx.Done():
			t.Stop()
		case <-t.C:
		}
	}
	c.status("stopped")
	return nil
}
func (c Connector) status(s string) {
	if c.Status != nil {
		c.Status(s)
	}
}
func (c Connector) dial(ctx context.Context, path, token string) (*websocket.Conn, error) {
	h := http.Header{}
	h.Set("Authorization", "Bearer "+token)
	ctx, end := context.WithTimeout(ctx, 10*time.Second)
	defer end()
	ws, response, e := websocket.Dial(ctx, protocol.WS(c.Registration.URL, path), &websocket.DialOptions{HTTPClient: c.Client, HTTPHeader: h, CompressionMode: websocket.CompressionDisabled})
	if e != nil && response != nil && (response.StatusCode == 401 || response.StatusCode == 403) {
		return nil, ErrRegistrationRejected
	}
	if e == nil {
		ws.SetReadLimit(protocol.MaxMessage)
	}
	return ws, e
}
func (c Connector) connect(parent context.Context) error {
	ctx, cancel := context.WithCancel(parent)
	defer cancel()
	ws, e := c.dial(ctx, protocol.AgentPath(c.Registration.Route), c.Registration.AgentToken)
	if e != nil {
		return e
	}
	defer ws.CloseNow()
	ws.SetReadLimit(2048)
	c.status("registered")
	var wg sync.WaitGroup
	defer func() { cancel(); wg.Wait() }()
	slots := make(chan struct{}, 8)
	for {
		typ, b, e := ws.Read(ctx)
		if e != nil {
			return e
		}
		var o protocol.Open
		if typ != websocket.MessageText || protocol.StrictJSON(b, &o, 2048) != nil || o.Validate() != nil || time.Now().UnixMilli() >= o.ExpiresAt || o.ExpiresAt > time.Now().Add(15*time.Second).UnixMilli() {
			return protocol.ErrInvalid
		}
		select {
		case slots <- struct{}{}:
		default:
			return errors.New("session capacity exceeded")
		}
		wg.Add(1)
		go func() { defer wg.Done(); defer func() { <-slots }(); c.session(ctx, o) }()
	}
}
func (c Connector) session(parent context.Context, o protocol.Open) {
	ctx, cancel := context.WithCancel(parent)
	defer cancel()
	deadline := time.UnixMilli(o.ExpiresAt)
	attachCtx, end := context.WithDeadline(ctx, deadline)
	ws, e := c.dial(attachCtx, protocol.AttachPath(c.Registration.Route, o.Session), o.Token)
	end()
	if e != nil {
		return
	}
	defer ws.CloseNow()
	local, e := (&net.Dialer{Timeout: 3 * time.Second}).DialContext(ctx, "tcp", c.Destination)
	if e != nil {
		return
	}
	defer local.Close()
	// NetConn disables its default limit. Reinstate it after construction. No deadlines
	// are applied to this wrapper (its cancellation semantics differ from TCP).
	remote := websocket.NetConn(ctx, ws, websocket.MessageBinary)
	ws.SetReadLimit(protocol.MaxMessage)
	defer remote.Close()
	var wg sync.WaitGroup
	wg.Add(2)
	for _, p := range [][2]io.ReadWriteCloser{{local, remote}, {remote, local}} {
		go func() {
			defer wg.Done()
			defer cancel()
			_, _ = io.CopyBuffer(p[1], onlyReader{p[0]}, make([]byte, protocol.MaxMessage))
		}()
	}
	<-ctx.Done()
	local.Close()
	ws.CloseNow()
	wg.Wait()
}

type onlyReader struct{ io.Reader }
