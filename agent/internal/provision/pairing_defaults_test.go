package provision

import (
	"bytes"
	"errors"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/protocol"
)

func TestPairingDefaultsToProvisionedPrimaryAndPreservesOverrides(t *testing.T) {
	for _, primary := range []string{"127.0.0.1:8765", "[::1]:8765", "192.0.2.10:8765"} {
		t.Run(primary, func(t *testing.T) {
			s := Store{filepath.Join(t.TempDir(), "state")}
			if e := s.SetupLocal(Settings{Name: "Synthetic desktop", Listen: primary, AlsoListen: []string{"127.0.0.1:9443"}}); e != nil {
				t.Fatal(e)
			}
			before := stateHashes(t, s)
			p, e := s.CreatePairing("", time.Now())
			if e != nil {
				t.Fatal(e)
			}
			if p.Endpoints[0].URL != "https://"+primary+"/" || p.Version != 1 {
				t.Fatal("wrong primary endpoint")
			}
			s.CancelPairing(p.SessionID)
			explicit, e := s.CreatePairing("https://127.0.0.1:9443", time.Now())
			if e != nil || explicit.Endpoints[0].URL != "https://127.0.0.1:9443/" {
				t.Fatal("explicit provisioned override", e)
			}
			s.CancelPairing(explicit.SessionID)
			for _, invalid := range []string{"http://" + primary, "https://127.0.0.1:22", "https://" + primary + "?", "https://" + primary + "/%2F", "https://user@" + primary} {
				if _, e = s.CreatePairing(invalid, time.Now()); !errors.Is(e, ErrPairingEndpoint) {
					t.Fatal("unprovisioned/invalid override accepted")
				}
			}
			reg := protocol.Registration{Version: 1, URL: "https://relay.example", Route: protocol.Random(16), AgentToken: protocol.Random(32), Admission: protocol.Random(32)}
			if e = s.Mutate(func() error { return s.SaveRelay(reg, primary) }); e != nil {
				t.Fatal(e)
			}
			p, e = s.CreatePairing("", time.Now())
			if e != nil {
				t.Fatal(e)
			}
			remote, e := s.RelayPairing(p, false)
			if e != nil || remote.Version != 2 || remote.TLSEndpoint != p.Endpoints[0].URL {
				t.Fatal("remote QR default")
			}
			direct, e := s.RelayPairing(p, true)
			if e != nil || direct.Version != 1 || direct.Relay != nil {
				t.Fatal("direct-only compatibility")
			}
			s.CancelPairing(p.SessionID)
			if e = s.SetRelayEnabled(false, false); e != nil {
				t.Fatal(e)
			}
			p, e = s.CreatePairing("", time.Now())
			if e != nil {
				t.Fatal(e)
			}
			disabled, e := s.RelayPairing(p, false)
			if e != nil || disabled.Version != 1 {
				t.Fatal("disabled relay QR")
			}
			for _, name := range []string{"agent.json", "certificate.pem", "key.pem", "token.sha256"} {
				after, _ := os.ReadFile(filepath.Join(s.Dir, name))
				if !bytes.Equal(before[name], after) {
					t.Fatal("pair changed installation", name)
				}
			}
		})
	}
}
