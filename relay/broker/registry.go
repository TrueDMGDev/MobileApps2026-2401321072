package broker

import (
	"crypto/sha256"
	"crypto/subtle"
	"encoding/hex"
	"encoding/json"
	"errors"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/protocol"
	"os"
	"path/filepath"
	"syscall"
	"time"
)

const noFollow = syscall.O_NOFOLLOW

// No plaintext registration credentials are retained in the registry.
type Entry struct {
	Route         string `json:"route"`
	Name          string `json:"name"`
	Created       int64  `json:"created"`
	AgentHash     string `json:"agentHash"`
	AdmissionHash string `json:"admissionHash"`
}
type Registry struct {
	Version     int               `json:"version"`
	Entries     []Entry           `json:"entries"`
	Invitations []InvitationEntry `json:"invitations,omitempty"`
}

func hash(s string) string { h := sha256.Sum256([]byte(s)); return hex.EncodeToString(h[:]) }
func authorized(s, h string) bool {
	return protocol.Token(s) && subtle.ConstantTimeCompare([]byte(hash(s)), []byte(h)) == 1
}
func LoadRegistry(path string, max int) (Registry, error) {
	var r Registry
	b, e := ReadPrivate(path, 512*1024)
	if e != nil {
		return r, e
	}
	if protocol.StrictJSON(b, &r, 512*1024) != nil || r.Version != 1 || len(r.Entries) > max || len(r.Invitations) > MaxInvitations {
		return r, protocol.ErrInvalid
	}
	seen := map[string]bool{}
	for _, v := range r.Entries {
		if !protocol.Route(v.Route) || seen[v.Route] || len(v.Name) > 80 || len(v.AgentHash) != 64 || len(v.AdmissionHash) != 64 {
			return r, protocol.ErrInvalid
		}
		seen[v.Route] = true
	}
	seen = map[string]bool{}
	for _, v := range r.Invitations {
		if !v.valid() || seen[v.ID] {
			return r, protocol.ErrInvalid
		}
		seen[v.ID] = true
	}
	return r, nil
}
func update(c Config, fn func(*Registry) error) error {
	if e := privateDir(filepath.Dir(c.Registry)); e != nil {
		return e
	}
	f, e := os.OpenFile(c.Registry+".lock", os.O_CREATE|os.O_RDWR|noFollow, 0600)
	if e != nil {
		return e
	}
	defer f.Close()
	// The same lock protects CLI writes and HTTP redemption. Critical sections
	// contain only bounded local file operations, never network I/O.
	deadline := time.Now().Add(2 * time.Second)
	for {
		e = syscall.Flock(int(f.Fd()), syscall.LOCK_EX|syscall.LOCK_NB)
		if e == nil {
			break
		}
		if (e != syscall.EWOULDBLOCK && e != syscall.EAGAIN) || time.Now().After(deadline) {
			return errors.New("registry busy; retry")
		}
		time.Sleep(5 * time.Millisecond)
	}
	defer syscall.Flock(int(f.Fd()), syscall.LOCK_UN)
	r, e := LoadRegistry(c.Registry, c.MaxRegistrations)
	if os.IsNotExist(e) {
		r = Registry{Version: 1}
	} else if e != nil {
		return e
	}
	if e = fn(&r); e != nil {
		return e
	}
	b, _ := json.MarshalIndent(r, "", "  ")
	tmp, e := os.CreateTemp(filepath.Dir(c.Registry), ".registry-*")
	if e != nil {
		return e
	}
	defer os.Remove(tmp.Name())
	if _, e = tmp.Write(b); e == nil {
		e = tmp.Sync()
	}
	tmp.Close()
	if e == nil {
		e = os.Rename(tmp.Name(), c.Registry)
	}
	if e == nil {
		d, err := os.Open(filepath.Dir(c.Registry))
		if err != nil {
			return err
		}
		defer d.Close()
		e = d.Sync()
	}
	return e
}
func Initialize(c Config) error { return update(c, func(r *Registry) error { return nil }) }
func Register(c Config, name, out string) (string, error) {
	if !labelValid(name) {
		return "", protocol.ErrInvalid
	}
	reg := protocol.Registration{Version: 1, URL: c.PublicURL, Route: protocol.Random(16), AgentToken: protocol.Random(32), Admission: protocol.Random(32)}
	b, _ := json.Marshal(reg)
	if e := WriteNew(out, b); e != nil {
		return "", e
	}
	e := update(c, func(r *Registry) error {
		if len(r.Entries) >= c.MaxRegistrations {
			return errors.New("registration limit")
		}
		r.Entries = append(r.Entries, Entry{reg.Route, name, time.Now().UnixMilli(), hash(reg.AgentToken), hash(reg.Admission)})
		return nil
	})
	if e != nil {
		os.Remove(out)
	}
	return reg.Route, e
}
func Revoke(c Config, route string) error {
	return update(c, func(r *Registry) error {
		for i, v := range r.Entries {
			if v.Route == route {
				r.Entries = append(r.Entries[:i], r.Entries[i+1:]...)
				return nil
			}
		}
		return errors.New("unknown route")
	})
}
