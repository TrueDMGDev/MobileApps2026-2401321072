package connector

import (
	"context"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/protocol"
	"github.com/coder/websocket"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"
)

func TestReconnectAfterAuthenticationAndStrictControlFailure(t *testing.T) {
	var attempts atomic.Int64
	reg := protocol.Registration{Version: 1, Route: protocol.Random(16), AgentToken: protocol.Random(32), Admission: protocol.Random(32)}
	s := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer "+reg.AgentToken {
			t.Error("wrong outer credential")
		}
		if attempts.Add(1) == 1 {
			w.WriteHeader(403)
			return
		}
		c, e := websocket.Accept(w, r, nil)
		if e != nil {
			return
		}
		defer c.CloseNow()
		c.Write(r.Context(), websocket.MessageText, []byte(`{"version":1,"type":"open","destination":"127.0.0.1:22"}`))
		c.Read(r.Context())
	}))
	defer s.Close()
	reg.URL = s.URL
	c := Connector{Registration: reg, Destination: "127.0.0.1:1", Allowed: []string{"127.0.0.1:1"}, Client: s.Client()}
	ctx, cancel := context.WithTimeout(context.Background(), 2200*time.Millisecond)
	defer cancel()
	if e := c.Run(ctx); e != nil {
		t.Fatal(e)
	}
	if attempts.Load() < 2 {
		t.Fatal("no bounded reconnect")
	}
	c.Destination = "127.0.0.1:22"
	if c.Validate() == nil {
		t.Fatal("arbitrary local forwarding")
	}
}
