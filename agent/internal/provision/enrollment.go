package provision

import (
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"syscall"
	"time"
	"unicode"
)

const MaxClients = 32

var ErrEnrollment = errors.New("enrollment rejected: expired, canceled, already used or invalid; generate a new QR locally")
var ErrPairingEndpoint = errors.New("pairing endpoint must be https:// followed by a configured concrete listener; omit --endpoint to use the primary listener")
var ErrPairingLimit = errors.New("four live pairing sessions exist; cancel a running pair command with Ctrl+C or wait up to 120 seconds, then retry")

type Endpoint struct {
	URL       string `json:"url"`
	Label     string `json:"label"`
	Transport string `json:"transport"`
}

// Pairing is deliberately never logged. Only the explicitly invoked local pair CLI displays it.
type Pairing struct {
	Protocol    string     `json:"protocol"`
	Version     int        `json:"version"`
	AgentID     string     `json:"agentId"`
	Name        string     `json:"name"`
	Endpoints   []Endpoint `json:"endpoints"`
	Fingerprint string     `json:"fingerprint"`
	SessionID   string     `json:"sessionId"`
	Secret      string     `json:"secret"`
	ExpiresAt   int64      `json:"expiresAt"`
	TLSEndpoint string     `json:"tlsEndpoint,omitempty"`
	Relay       *PairRelay `json:"relay,omitempty"`
}
type Client struct {
	ID         string `json:"id"`
	Name       string `json:"name"`
	EnrolledAt int64  `json:"enrolledAt"`
	Hash       string `json:"hash,omitempty"`
}
type Session struct {
	ID        string `json:"id"`
	Hash      string `json:"hash"`
	ExpiresAt int64  `json:"expiresAt"`
}
type registry struct {
	Clients  []Client  `json:"clients"`
	Sessions []Session `json:"sessions"`
}
type EnrollmentRequest struct {
	AgentID    string `json:"agentId"`
	SessionID  string `json:"sessionId"`
	Secret     string `json:"secret"`
	ClientName string `json:"clientName"`
}
type Issued struct {
	AgentID    string `json:"agentId"`
	ClientID   string `json:"clientId"`
	Token      string `json:"token"`
	EnrolledAt int64  `json:"enrolledAt"`
}

func randomString(n int) (string, error) {
	b := make([]byte, n)
	_, e := rand.Read(b)
	return base64.RawURLEncoding.EncodeToString(b), e
}
func hash(v string) string     { h := sha256.Sum256([]byte(v)); return hex.EncodeToString(h[:]) }
func matches(v, h string) bool { return subtle.ConstantTimeCompare([]byte(hash(v)), []byte(h)) == 1 }
func validName(v string) bool {
	return len(v) > 0 && len(v) <= 64 && strings.TrimSpace(v) == v && !strings.ContainsFunc(v, unicode.IsControl)
}

// flock serializes processes as well as goroutines; each operation opens a distinct descriptor.
// The lock inode is never replaced. Registry replacement is an fsync + atomic rename.
func (s Store) locked(fn func(*registry) error) error {
	if private(s.Dir, true) != nil {
		return ErrStore
	}
	p := filepath.Join(s.Dir, "registry.lock")
	f, e := os.OpenFile(p, os.O_CREATE|os.O_RDWR|syscall.O_NOFOLLOW, 0600)
	if e != nil {
		return ErrStore
	}
	defer f.Close()
	if private(p, false) != nil {
		return ErrStore
	}
	if e = syscall.Flock(int(f.Fd()), syscall.LOCK_EX); e != nil {
		return ErrStore
	}
	defer syscall.Flock(int(f.Fd()), syscall.LOCK_UN)
	var r registry
	if _, e = os.Lstat(filepath.Join(s.Dir, "clients.json")); e == nil {
		b, e := s.read("clients.json")
		if e != nil || json.Unmarshal(b, &r) != nil || len(r.Clients) > MaxClients || len(r.Sessions) > 4 {
			return ErrStore
		}
	} else if !os.IsNotExist(e) {
		return ErrStore
	}
	if e = fn(&r); e != nil {
		return e
	}
	return nil
}
func (s Store) persist(r *registry) error {
	b, e := json.Marshal(r)
	if e != nil || len(b) > 16384 {
		return ErrStore
	}
	return s.write("clients.json", b)
}
func (s Store) CreatePairing(endpoint string, now time.Time) (Pairing, error) {
	var out Pairing
	c, e := s.Load()
	if e != nil {
		return out, e
	}
	// Only advertise the actual configured listener. Additional names/addresses require explicit reprovisioning.
	if endpoint == "" {
		endpoint = "https://" + c.Listen + "/"
	}
	u, e := url.Parse(endpoint)
	if e != nil || u.Scheme != "https" || u.User != nil || u.RawQuery != "" || u.ForceQuery || u.RawPath != "" || u.Opaque != "" || u.Fragment != "" || (u.Path != "" && u.Path != "/") || !configured(c, u.Host) {
		return out, ErrPairingEndpoint
	}
	finger, e := s.Fingerprint()
	if e != nil {
		return out, e
	}
	id, e := randomString(16)
	if e != nil {
		return out, ErrStore
	}
	secret, e := randomString(32)
	if e != nil {
		return out, ErrStore
	}
	expires := now.Add(120 * time.Second).UnixMilli()
	e = s.locked(func(r *registry) error {
		live := []Session{}
		for _, v := range r.Sessions {
			if v.ExpiresAt > now.UnixMilli() {
				live = append(live, v)
			}
		}
		if len(live) >= 4 {
			return ErrPairingLimit
		}
		r.Sessions = append(live, Session{id, hash(secret), expires})
		return s.persist(r)
	})
	if e == nil {
		out = Pairing{Protocol: "deckline-pair", Version: 1, AgentID: c.ID, Name: c.Name, Endpoints: []Endpoint{{"https://" + u.Host + "/", "Direct", "direct"}}, Fingerprint: finger, SessionID: id, Secret: secret, ExpiresAt: expires}
	}
	return out, e
}
func (s Store) CancelPairing(id string) error {
	return s.locked(func(r *registry) error {
		live := []Session{}
		for _, v := range r.Sessions {
			if v.ID != id {
				live = append(live, v)
			}
		}
		r.Sessions = live
		return s.persist(r)
	})
}
func (s Store) Enroll(q EnrollmentRequest, now time.Time) (Issued, error) {
	var out Issued
	c, e := s.Load()
	if e != nil {
		return out, e
	}
	if q.AgentID != c.ID || len(q.Secret) != 43 || len(q.SessionID) != 22 || !validName(q.ClientName) {
		return out, ErrEnrollment
	}
	e = s.locked(func(r *registry) error {
		at := -1
		for i, v := range r.Sessions {
			valid := matches(q.Secret, v.Hash)
			if v.ID == q.SessionID && valid && v.ExpiresAt > now.UnixMilli() {
				at = i
			}
		}
		if at < 0 || len(r.Clients) >= MaxClients {
			return ErrEnrollment
		}
		id, e := randomString(16)
		if e != nil {
			return ErrStore
		}
		token, e := randomString(32)
		if e != nil {
			return ErrStore
		}
		r.Clients = append(r.Clients, Client{id, q.ClientName, now.UnixMilli(), hash(token)})
		r.Sessions = append(r.Sessions[:at], r.Sessions[at+1:]...)
		if e = s.persist(r); e != nil {
			return e
		}
		out = Issued{c.ID, id, token, now.UnixMilli()}
		return nil
	})
	return out, e
}
func (s Store) Clients() ([]Client, error) {
	var out []Client
	e := s.locked(func(r *registry) error {
		for _, c := range r.Clients {
			c.Hash = ""
			out = append(out, c)
		}
		return nil
	})
	return out, e
}
func (s Store) RevokeClient(id string) error {
	return s.locked(func(r *registry) error {
		for i, c := range r.Clients {
			if c.ID == id {
				r.Clients = append(r.Clients[:i], r.Clients[i+1:]...)
				return s.persist(r)
			}
		}
		return errors.New("client not found; legacy shared access uses revoke-token")
	})
}
func (s Store) authorizedClient(token string) bool {
	if len(token) != 43 {
		return false
	}
	ok := false
	e := s.locked(func(r *registry) error {
		for _, c := range r.Clients {
			if matches(token, c.Hash) {
				ok = true
			}
		}
		return nil
	})
	return e == nil && ok
}

func configured(c Settings, address string) bool {
	for _, a := range c.Addresses() {
		if a == address {
			return true
		}
	}
	return false
}

// ClientIdentity resolves only independently enrolled tokens. Legacy telemetry
// credentials deliberately have no execution principal and acquire no grants.
func (s Store) ClientIdentity(token string) string {
	if len(token) != 43 {
		return ""
	}
	id := ""
	e := s.locked(func(r *registry) error {
		for _, c := range r.Clients {
			if matches(token, c.Hash) {
				id = c.ID
			}
		}
		return nil
	})
	if e != nil {
		return ""
	}
	return id
}
func (s Store) ClientActive(id string) bool {
	clients, e := s.Clients()
	if e != nil {
		return false
	}
	for _, c := range clients {
		if c.ID == id {
			return true
		}
	}
	return false
}
