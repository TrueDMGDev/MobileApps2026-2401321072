package broker_test

import (
	"bytes"
	"context"
	"encoding/json"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/broker"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/enrollment"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/protocol"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"sync"
	"testing"
	"time"
)

func invitationServer(t *testing.T) (broker.Config, *httptest.Server, *broker.Server) {
	t.Helper()
	dir := t.TempDir()
	os.Chmod(dir, 0700)
	c := broker.Default(dir)
	ts := httptest.NewUnstartedServer(nil)
	c.PublicURL = "https://" + ts.Listener.Addr().String()
	if e := broker.Initialize(c); e != nil {
		t.Fatal(e)
	}
	b, e := broker.New(context.Background(), c)
	if e != nil {
		t.Fatal(e)
	}
	ts.Config.Handler = b
	ts.StartTLS()
	t.Cleanup(func() { b.Close(); ts.Close() })
	return c, ts, b
}

func TestConcurrentInvitationRedemptionAndLostResponse(t *testing.T) {
	c, ts, _ := invitationServer(t)
	now := time.Now()
	i, e := broker.Invite(c, "Computer", 5*time.Minute, now)
	if e != nil {
		t.Fatal(e)
	}
	key := protocol.Random(32)
	q := protocol.Redemption{Version: 1, Origin: i.Origin, ID: i.ID, Token: i.Token, Recovery: key}
	var wg sync.WaitGroup
	success := make(chan protocol.Receipt, 12)
	fail := make(chan error, 12)
	for range 12 {
		wg.Add(1)
		go func() {
			defer wg.Done()
			r, e := broker.Redeem(c, q, now)
			if e != nil {
				fail <- e
			} else {
				success <- r
			}
		}()
	}
	wg.Wait()
	close(success)
	close(fail)
	for e := range fail {
		t.Fatal(e)
	}
	var first protocol.Receipt
	for r := range success {
		if first.Sealed == "" {
			first = r
		}
		if r != first {
			t.Fatal("duplicate registration")
		}
	}
	registry, e := broker.LoadRegistry(c.Registry, c.MaxRegistrations)
	if e != nil || len(registry.Entries) != 1 {
		t.Fatal("not single use")
	}
	// An unrelated recovery secret cannot replay a spent invitation.
	q.Recovery = protocol.Random(32)
	if _, e = broker.Redeem(c, q, now); e == nil {
		t.Fatal("spent invitation retrieves credentials")
	}
	// Simulate a response lost AFTER commit, including a restarted handler and
	// recovery after original invitation expiry. Same durable key recovers once.
	q.Recovery = key
	r, e := broker.Redeem(c, q, now.Add(6*time.Minute))
	if e != nil || r != first {
		t.Fatal("lost response recovery", e)
	}
	if _, e = broker.Redeem(c, q, now.Add(11*time.Minute)); e == nil {
		t.Fatal("unbounded recovery")
	}
	reg, e := enrollment.Redeem(context.Background(), i, key, ts.Client())
	if e != nil {
		t.Fatal(e)
	}
	bytesOnDisk, _ := os.ReadFile(c.Registry)
	for _, secret := range []string{i.Token, key, reg.AgentToken, reg.Admission} {
		if bytes.Contains(bytesOnDisk, []byte(secret)) {
			t.Fatal("plaintext secret in registry")
		}
	}
	if reg.AgentToken == reg.Admission {
		t.Fatal("role credentials shared")
	}
}

func TestInvitationExpiryCancellationBoundsAndRegistryCompatibility(t *testing.T) {
	c, _, _ := invitationServer(t)
	now := time.Now()
	i, e := broker.Invite(c, "Cancel", time.Minute, now)
	if e != nil {
		t.Fatal(e)
	}
	q := protocol.Redemption{Version: 1, Origin: i.Origin, ID: i.ID, Token: i.Token, Recovery: protocol.Random(32)}
	if _, e = broker.Redeem(c, q, now.Add(time.Minute)); e == nil {
		t.Fatal("expiry")
	}
	if e = broker.RevokeInvitation(c, i.ID); e != nil {
		t.Fatal(e)
	}
	if _, e = broker.Redeem(c, q, now); e == nil {
		t.Fatal("cancellation")
	}
	for range broker.MaxInvitations {
		if _, e = broker.Invite(c, "Bounded", time.Minute, now); e != nil {
			t.Fatal(e)
		}
	}
	if _, e = broker.Invite(c, "Overflow", time.Minute, now); e == nil {
		t.Fatal("unbounded invitations")
	}
	if _, e = broker.Invite(c, "Cleanup", time.Minute, now.Add(2*time.Minute)); e != nil {
		t.Fatal(e)
	}
	r, e := broker.LoadRegistry(c.Registry, c.MaxRegistrations)
	if e != nil || len(r.Invitations) != 1 {
		t.Fatal("expiry cleanup")
	}
	for _, ttl := range []time.Duration{time.Second, 16 * time.Minute} {
		if _, e = broker.Invite(c, "invalid", ttl, now); e == nil {
			t.Fatal("TTL")
		}
	}
	if _, e = broker.Invite(c, "line\nbreak", time.Minute, now); e == nil {
		t.Fatal("terminal injection")
	}
}

func TestInvitationConcurrentDistinctAgentsHaveOnlyOneWinner(t *testing.T) {
	c, _, _ := invitationServer(t)
	i, e := broker.Invite(c, "race", time.Minute, time.Now())
	if e != nil {
		t.Fatal(e)
	}
	results := make(chan error, 16)
	for range 16 {
		go func() {
			_, err := broker.Redeem(c, protocol.Redemption{Version: 1, Origin: i.Origin, ID: i.ID, Token: i.Token, Recovery: protocol.Random(32)}, time.Now())
			results <- err
		}()
	}
	winners := 0
	for range 16 {
		if <-results == nil {
			winners++
		}
	}
	if winners != 1 {
		t.Fatal("single-use race winners", winners)
	}
	r, e := broker.LoadRegistry(c.Registry, c.MaxRegistrations)
	if e != nil || len(r.Entries) != 1 {
		t.Fatal("duplicate registrations")
	}
}

func TestLiveInvitationHTTPValidationAndRateLimits(t *testing.T) {
	c, ts, _ := invitationServer(t)
	i, e := broker.Invite(c, "live", 5*time.Minute, time.Now())
	if e != nil {
		t.Fatal(e)
	}
	// A CLI-style registry update is immediately recognized by running server.
	reg, e := enrollment.Redeem(context.Background(), i, protocol.Random(32), ts.Client())
	if e != nil {
		t.Fatal(e)
	}
	if reg.URL != c.PublicURL {
		t.Fatal("origin binding")
	}
	other, e := broker.Invite(c, "revoked live", time.Minute, time.Now())
	if e != nil {
		t.Fatal(e)
	}
	if e = broker.RevokeInvitation(c, other.ID); e != nil {
		t.Fatal(e)
	}
	if _, e = enrollment.Redeem(context.Background(), other, protocol.Random(32), ts.Client()); e != enrollment.ErrDenied {
		t.Fatal("live revoke", e)
	}
	q := protocol.Redemption{Version: 1, Origin: i.Origin, ID: i.ID, Token: i.Token, Recovery: protocol.Random(32)}
	q.Origin = "https://wrong.example"
	if _, e = broker.Redeem(c, q, time.Now()); e == nil {
		t.Fatal("origin confusion")
	}
	for _, body := range []string{`{}`, `{"version":1,"version":1}`, strings.Repeat("x", 2049)} {
		response, e := ts.Client().Post(ts.URL+protocol.RedeemPath, "application/json", strings.NewReader(body))
		if e != nil {
			t.Fatal(e)
		}
		response.Body.Close()
		if response.StatusCode != 400 {
			t.Fatal("body size/schema", response.StatusCode)
		}
	}
	q.Origin = i.Origin
	b, _ := json.Marshal(q)
	limited := false
	for range 35 {
		response, e := ts.Client().Post(ts.URL+protocol.RedeemPath, "application/json", bytes.NewReader(b))
		if e != nil {
			t.Fatal(e)
		}
		response.Body.Close()
		if response.StatusCode == 429 {
			limited = true
			break
		}
		if response.StatusCode != 403 {
			t.Fatal(response.StatusCode)
		}
	}
	if !limited {
		t.Fatal("brute force not limited")
	}
	request, _ := http.NewRequest("POST", ts.URL+protocol.RedeemPath+"?token=redacted", bytes.NewReader(b))
	request.Header.Set("Content-Type", "application/json")
	response, e := ts.Client().Do(request)
	if e != nil {
		t.Fatal(e)
	}
	response.Body.Close()
	if response.StatusCode != 400 {
		t.Fatal("query accepted")
	}
}
