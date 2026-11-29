package provision

import (
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"encoding/pem"
	"errors"
	"net"
	"os"
	"path/filepath"
	"syscall"
	"time"

	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/protocol"
)

// Mutate serializes stopped-agent operations against both serve and other CLIs.
// No identity or credential files are replaced by acquiring this lock.
func (s Store) Mutate(fn func() error) error {
	if _, e := s.Load(); e != nil {
		return e
	}
	f, e := os.OpenFile(filepath.Join(s.Dir, "serve.lock"), os.O_CREATE|os.O_RDWR|syscall.O_NOFOLLOW, 0600)
	if e != nil {
		return ErrStore
	}
	defer f.Close()
	if syscall.Flock(int(f.Fd()), syscall.LOCK_EX|syscall.LOCK_NB) != nil {
		return errors.New("stop decklined serve before configuration changes; restart it afterwards")
	}
	defer syscall.Flock(int(f.Fd()), syscall.LOCK_UN)
	return fn()
}
func (s Store) Validate() error {
	c, e := s.Load()
	if e != nil {
		return e
	}
	b, e := s.read("certificate.pem")
	if e != nil {
		return e
	}
	p, _ := pem.Decode(b)
	if p == nil {
		return ErrStore
	}
	cert, e := x509.ParseCertificate(p.Bytes)
	if e != nil {
		return ErrStore
	}
	if time.Now().Before(cert.NotBefore) || !time.Now().Before(cert.NotAfter) {
		return errors.New("agent certificate is not currently valid; explicitly renew using configure and re-pair clients")
	}
	key, e := s.read("key.pem")
	if e != nil {
		return e
	}
	if _, e = tls.X509KeyPair(b, key); e != nil {
		return errors.New("agent certificate and private key do not match")
	}
	for _, address := range c.Addresses() {
		h, _, _ := net.SplitHostPort(address)
		if cert.VerifyHostname(h) != nil {
			return errors.New("listener is outside existing certificate SANs; use explicit configure and re-pair clients")
		}
	}
	_, e = s.Relay()
	return e
}

// UpdateSettings preserves the certificate and fails if an endpoint would require
// new TLS trust. Legacy configure remains the explicit certificate-changing path.
func (s Store) UpdateSettings(c Settings) error {
	return s.Mutate(func() error {
		old, e := s.Load()
		if e != nil {
			return e
		}
		if !c.valid() {
			return ErrStore
		}
		c.ID = old.ID
		b, e := s.read("certificate.pem")
		if e != nil {
			return e
		}
		p, _ := pem.Decode(b)
		if p == nil {
			return ErrStore
		}
		cert, e := x509.ParseCertificate(p.Bytes)
		if e != nil {
			return ErrStore
		}
		for _, address := range c.Addresses() {
			h, _, _ := net.SplitHostPort(address)
			if cert.VerifyHostname(h) != nil {
				return errors.New("new address requires certificate replacement; use configure explicitly, then re-pair Android trust")
			}
		}
		relay, e := s.Relay()
		if e != nil {
			return e
		}
		if relay != nil {
			found := false
			for _, a := range c.Addresses() {
				if a == relay.Destination {
					found = true
				}
			}
			if !found {
				return errors.New("retain the relay destination listener or disconnect --forget before removing it")
			}
		}
		b, _ = json.MarshalIndent(c, "", "  ")
		return s.write("agent.json", b)
	})
}

// SetupLocal publishes a complete fresh state with one directory rename. A sibling
// lock prevents cooperating setup processes from overwriting one another.
func (s Store) SetupLocal(c Settings) error {
	if !c.valid() {
		return ErrStore
	}
	parent := filepath.Dir(s.Dir)
	if e := os.MkdirAll(parent, 0700); e != nil {
		return e
	}
	lock, e := os.OpenFile(filepath.Join(parent, "."+filepath.Base(s.Dir)+".setup.lock"), os.O_CREATE|os.O_RDWR|syscall.O_NOFOLLOW, 0600)
	if e != nil {
		return ErrStore
	}
	defer lock.Close()
	if syscall.Flock(int(lock.Fd()), syscall.LOCK_EX|syscall.LOCK_NB) != nil {
		return errors.New("setup is already running")
	}
	defer syscall.Flock(int(lock.Fd()), syscall.LOCK_UN)
	if _, e = os.Lstat(s.Dir); !os.IsNotExist(e) {
		return errors.New("state already exists; use setup to review it or config set to update safely")
	}
	tmp, e := os.MkdirTemp(parent, ".deckline-setup-")
	if e != nil {
		return e
	}
	defer os.RemoveAll(tmp)
	stage := Store{Dir: filepath.Join(tmp, "state")}
	if _, e = stage.Initialize(c); e != nil {
		return e
	}
	// QR enrollment is recommended; the unused legacy capability is revoked.
	if e = stage.Revoke(); e != nil {
		return e
	}
	if e = stage.Validate(); e != nil {
		return e
	}
	if _, e = os.Lstat(s.Dir); !os.IsNotExist(e) {
		return errors.New("state appeared during setup; refusing to replace it")
	}
	if e = os.Rename(stage.Dir, s.Dir); e != nil {
		return e
	}
	d, e := os.Open(parent)
	if e != nil {
		return e
	}
	defer d.Close()
	return d.Sync()
}
func (s Store) SaveRelay(reg protocol.Registration, destination string) error {
	settings, e := s.Load()
	if e != nil {
		return e
	}
	found := false
	for _, a := range settings.Addresses() {
		if a == destination {
			found = true
		}
	}
	if !found || reg.Validate() != nil {
		return ErrStore
	}
	b, _ := json.Marshal(RelaySettings{Registration: reg, Destination: destination})
	return s.write("relay.json", b)
}
func (s Store) SetRelayEnabled(enabled, forget bool) error {
	return s.Mutate(func() error {
		if forget {
			for _, name := range []string{"relay.json", "relay-pending.json"} {
				if e := os.Remove(filepath.Join(s.Dir, name)); e != nil && !os.IsNotExist(e) {
					return e
				}
			}
			d, e := os.Open(s.Dir)
			if e != nil {
				return e
			}
			defer d.Close()
			return d.Sync()
		}
		r, e := s.Relay()
		if e != nil {
			return e
		}
		if r == nil {
			return errors.New("no relay configured; use relay connect with a fresh invitation")
		}
		r.Disabled = !enabled
		b, _ := json.Marshal(r)
		return s.write("relay.json", b)
	})
}

type PendingRelay struct {
	Invitation  protocol.Invitation `json:"invitation"`
	Recovery    string              `json:"recovery"`
	Destination string              `json:"destination"`
}

func (s Store) PendingRelay() (*PendingRelay, error) {
	if _, e := os.Lstat(filepath.Join(s.Dir, "relay-pending.json")); os.IsNotExist(e) {
		return nil, nil
	}
	b, e := s.read("relay-pending.json")
	if e != nil {
		return nil, e
	}
	var p PendingRelay
	if protocol.StrictJSON(b, &p, 4096) != nil || p.Invitation.Validate() != nil || !protocol.Token(p.Recovery) || p.Recovery == p.Invitation.Token {
		return nil, ErrStore
	}
	return &p, nil
}
func (s Store) SavePendingRelay(p PendingRelay) error {
	if p.Invitation.Validate() != nil || !protocol.Token(p.Recovery) || p.Recovery == p.Invitation.Token {
		return ErrStore
	}
	b, _ := json.Marshal(p)
	return s.write("relay-pending.json", b)
}
func (s Store) CompletePendingRelay(reg protocol.Registration, destination string) error {
	if e := s.SaveRelay(reg, destination); e != nil {
		return e
	}
	if e := os.Remove(filepath.Join(s.Dir, "relay-pending.json")); e != nil {
		return e
	}
	d, e := os.Open(s.Dir)
	if e != nil {
		return e
	}
	defer d.Close()
	return d.Sync()
}
