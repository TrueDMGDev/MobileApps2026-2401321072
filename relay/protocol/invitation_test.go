package protocol

import (
	"encoding/base64"
	"encoding/json"
	"strings"
	"testing"
	"time"
)

func TestInvitationOriginAndRecoveryBinding(t *testing.T) {
	for _, raw := range []string{"http://relay.example", "https://user@relay.example", "https://relay.example/path", "https://relay.example?", "https://relay.example?q=x", "https://relay.example#x", "https://relay.example.", "https://ré lay.example", "https://relay.example:", "https://relay.example:000443", "https://relay.example:65536", "https://[fe80::1%25eth0]", "https://0.0.0.0", "https://-relay.example", "https://relay..example", "https://relay.example\\@evil.example"} {
		if _, e := CanonicalOrigin(raw); e == nil {
			t.Fatalf("unsafe origin accepted: %q", raw)
		}
	}
	for raw, want := range map[string]string{"https://Relay.Example:443/": "https://relay.example", "https://[::1]:9443": "https://[::1]:9443", "https://127.0.0.1:9443": "https://127.0.0.1:9443"} {
		got, e := CanonicalOrigin(raw)
		if e != nil || got != want {
			t.Fatalf("canonical %s %s %v", raw, got, e)
		}
	}
	i := Invitation{1, "https://relay.example", Random(16), Random(32), time.Now().Add(time.Minute).UnixMilli()}
	encoded, e := i.Encode()
	if e != nil {
		t.Fatal(e)
	}
	decoded, e := ParseInvitation(encoded)
	if e != nil || decoded != i {
		t.Fatal("round trip")
	}
	b, _ := json.Marshal(i)
	b = append(b[:len(b)-1], []byte(`,"version":1}`)...)
	for _, raw := range []string{encoded + "=", strings.Repeat("x", 2049), "DLI1:" + base64.RawURLEncoding.EncodeToString(b), strings.Replace(encoded, "DLI1:", "DLI2:", 1)} {
		if _, e := ParseInvitation(raw); e == nil {
			t.Fatal("invalid invitation accepted")
		}
	}
	key := Random(32)
	reg := Registration{1, i.Origin, Random(16), Random(32), Random(32)}
	r, e := SealRegistration(reg, key, i.ID)
	if e != nil {
		t.Fatal(e)
	}
	got, e := r.Open(key, i.Origin, i.ID)
	if e != nil || got != reg {
		t.Fatal("recovery")
	}
	if strings.Contains(r.Sealed, reg.AgentToken) || strings.Contains(r.Sealed, reg.Admission) {
		t.Fatal("plaintext credential")
	}
	for _, args := range [][3]string{{Random(32), i.Origin, i.ID}, {key, "https://other.example", i.ID}, {key, i.Origin, Random(16)}} {
		if _, e := r.Open(args[0], args[1], args[2]); e == nil {
			t.Fatal("recovery bound to wrong context")
		}
	}
}
