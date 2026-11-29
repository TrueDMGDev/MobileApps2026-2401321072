package enrollment_test

import (
	"context"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/enrollment"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/protocol"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"
)

func TestTLSOriginAndRedirectRejection(t *testing.T) {
	var targetRequests atomic.Int32
	target := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { targetRequests.Add(1); w.WriteHeader(200) }))
	defer target.Close()
	var sourceRequests atomic.Int32
	source := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		sourceRequests.Add(1)
		http.Redirect(w, r, target.URL+protocol.RedeemPath, http.StatusTemporaryRedirect)
	}))
	defer source.Close()
	i := protocol.Invitation{Version: 1, Origin: source.URL, ID: protocol.Random(16), Token: protocol.Random(32), ExpiresAt: time.Now().Add(time.Minute).UnixMilli()}
	if _, e := enrollment.Redeem(context.Background(), i, protocol.Random(32), nil); e != enrollment.ErrTLS {
		t.Fatal("invalid certificate not rejected", e)
	}
	if sourceRequests.Load() != 0 {
		t.Fatal("invitation transmitted before TLS validation")
	}
	if _, e := enrollment.Redeem(context.Background(), i, protocol.Random(32), source.Client()); e != enrollment.ErrRedirect {
		t.Fatal("redirect", e)
	}
	if targetRequests.Load() != 0 {
		t.Fatal("secret forwarded across origin")
	}
	i.Origin = "http://relay.example"
	if _, e := enrollment.Redeem(context.Background(), i, protocol.Random(32), nil); e == nil {
		t.Fatal("insecure origin")
	}
}
