package broker

import (
	"encoding/json"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/protocol"
	"io"
	"net"
	"net/http"
	"time"
)

func (s *Server) redeemHTTP(w http.ResponseWriter, r *http.Request) {
	// CLI direct TLS or explicitly protected reverse-proxy mode. Never infer trust
	// from attacker-controlled forwarded headers. NPM must provide HTTPS externally.
	if r.Method != "POST" || r.URL.RawQuery != "" || r.URL.ForceQuery || r.URL.RawPath != "" || r.Header.Get("Content-Type") != "application/json" {
		w.WriteHeader(400)
		return
	}
	host, _, _ := net.SplitHostPort(r.RemoteAddr)
	if !s.allowed("redemption:global") || !s.allowed("redemption:ip:"+host) {
		w.WriteHeader(429)
		return
	}
	controller := http.NewResponseController(w)
	_ = controller.SetReadDeadline(time.Now().Add(5 * time.Second))
	_ = controller.SetWriteDeadline(time.Now().Add(10 * time.Second))
	b, e := io.ReadAll(http.MaxBytesReader(w, r.Body, 2048))
	var q protocol.Redemption
	if e != nil || protocol.StrictJSON(b, &q, 2048) != nil || !protocol.Route(q.ID) {
		w.WriteHeader(400)
		return
	}
	if !s.allowed("redemption:id:" + q.ID) {
		w.WriteHeader(429)
		return
	}
	receipt, e := Redeem(s.config, q, time.Now())
	if e != nil {
		w.WriteHeader(403)
		return
	}
	w.Header().Set("Content-Type", "application/json")
	_ = json.NewEncoder(w).Encode(receipt)
}
