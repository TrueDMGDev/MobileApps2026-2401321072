// Package actions implements locally defined capabilities, never remote command input.
package actions

import (
	"encoding/json"
	"errors"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/protocol"
	"net/url"
	"os"
	"path/filepath"
	"reflect"
	"regexp"
	"strings"
	"syscall"
	"time"
	"unicode"
	"unicode/utf8"
)

const MaxActions = 64

var ErrRegistry = errors.New("invalid private action registry")
var IDPattern = regexp.MustCompile(`^[A-Za-z0-9_.-]{1,64}$`)

type Definition struct {
	ID             string   `json:"id"`
	Name           string   `json:"name"`
	Description    string   `json:"description"`
	Type           string   `json:"type"`
	Enabled        bool     `json:"enabled"`
	Icon           string   `json:"icon,omitempty"`
	Confirmation   bool     `json:"confirmation"`
	TimeoutSeconds int      `json:"timeoutSeconds"`
	Executable     string   `json:"executable,omitempty"`
	Arguments      []string `json:"arguments,omitempty"`
	DesktopID      string   `json:"desktopId,omitempty"`
	URL            string   `json:"url,omitempty"`
	Shortcut       string   `json:"shortcut,omitempty"`
	System         string   `json:"system,omitempty"`
}
type Registry struct {
	Version int                 `json:"version"`
	Actions []Definition        `json:"actions"`
	Grants  map[string][]string `json:"grants"`
}
type Store struct{ Dir string }

func Text(s string, max int, empty bool) bool {
	return utf8.ValidString(s) && len(s) <= max && (empty || strings.TrimSpace(s) != "") && strings.IndexFunc(s, unicode.IsControl) < 0
}
func (d Definition) Validate() error {
	if d.ID == "." || d.ID == ".." || !IDPattern.MatchString(d.ID) || !Text(d.Name, 64, false) || !Text(d.Description, 256, true) || !Text(d.Icon, 40, true) || d.TimeoutSeconds < 1 || d.TimeoutSeconds > 60 || len(d.Arguments) > 32 {
		return ErrRegistry
	}
	if d.Icon != "" && !IDPattern.MatchString(d.Icon) {
		return ErrRegistry
	}
	for _, a := range d.Arguments {
		if len(a) > 512 || !utf8.ValidString(a) || strings.ContainsRune(a, 0) {
			return ErrRegistry
		}
	}
	switch d.Type {
	case "command":
		if !filepath.IsAbs(d.Executable) || len(d.Executable) > 1024 || !Text(d.Executable, 1024, false) || d.DesktopID != "" || d.URL != "" || d.Shortcut != "" || d.System != "" {
			return ErrRegistry
		}
		switch filepath.Base(d.Executable) {
		case "sudo", "doas", "pkexec":
			return ErrRegistry
		}
	case "application":
		if !Text(d.DesktopID, 180, false) || !strings.HasSuffix(d.DesktopID, ".desktop") || strings.ContainsAny(d.DesktopID, "/\\") || d.Executable != "" || len(d.Arguments) != 0 || d.URL != "" || d.Shortcut != "" || d.System != "" {
			return ErrRegistry
		}
	case "url":
		u, e := url.Parse(d.URL)
		if e != nil || (u.Scheme != "https" && u.Scheme != "http") || u.Hostname() == "" || u.User != nil || !Text(d.URL, 2048, false) || d.Executable != "" || len(d.Arguments) != 0 || d.DesktopID != "" || d.Shortcut != "" || d.System != "" {
			return ErrRegistry
		}
	case "shortcut":
		if !regexp.MustCompile(`^[A-Za-z0-9_+]{1,80}$`).MatchString(d.Shortcut) || d.Executable != "" || len(d.Arguments) != 0 || d.DesktopID != "" || d.URL != "" || d.System != "" {
			return ErrRegistry
		}
	case "system":
		if d.System != "lock" && d.System != "suspend" && d.System != "restart" && d.System != "shutdown" {
			return ErrRegistry
		}
		if d.System != "lock" && !d.Confirmation {
			return ErrRegistry
		}
		if d.Executable != "" || len(d.Arguments) != 0 || d.DesktopID != "" || d.URL != "" || d.Shortcut != "" {
			return ErrRegistry
		}
	default:
		return ErrRegistry
	}
	return nil
}
func (r Registry) validate() error {
	if r.Version != 1 || r.Grants == nil || len(r.Actions) > MaxActions || len(r.Grants) > 32 {
		return ErrRegistry
	}
	ids := map[string]bool{}
	for _, d := range r.Actions {
		if d.Validate() != nil || ids[d.ID] {
			return ErrRegistry
		}
		ids[d.ID] = true
	}
	for client, grants := range r.Grants {
		if !IDPattern.MatchString(client) || len(grants) > MaxActions {
			return ErrRegistry
		}
		seen := map[string]bool{}
		for _, id := range grants {
			if !ids[id] || seen[id] {
				return ErrRegistry
			}
			seen[id] = true
		}
	}
	return nil
}
func (s Store) locked(fn func() error) error {
	st, e := os.Lstat(s.Dir)
	if e != nil || !st.IsDir() || st.Mode().Perm()&0077 != 0 {
		return ErrRegistry
	}
	f, e := os.OpenFile(filepath.Join(s.Dir, "actions.lock"), os.O_CREATE|os.O_RDWR|syscall.O_NOFOLLOW, 0600)
	if e != nil {
		return ErrRegistry
	}
	defer f.Close()
	if st, e = f.Stat(); e != nil || st.Mode().Perm()&0077 != 0 {
		return ErrRegistry
	}
	// Local state is small. Nonblocking acquisition avoids an unbounded network wait.
	deadline := time.Now().Add(250 * time.Millisecond)
	for syscall.Flock(int(f.Fd()), syscall.LOCK_EX|syscall.LOCK_NB) != nil {
		if time.Now().After(deadline) {
			return ErrRegistry
		}
		time.Sleep(2 * time.Millisecond)
	}
	defer syscall.Flock(int(f.Fd()), syscall.LOCK_UN)
	return fn()
}
func (s Store) read(name string, value any, missing bool) error {
	f, e := os.OpenFile(filepath.Join(s.Dir, name), os.O_RDONLY|syscall.O_NOFOLLOW, 0)
	if os.IsNotExist(e) && missing {
		return nil
	}
	if e != nil {
		return ErrRegistry
	}
	defer f.Close()
	st, e := f.Stat()
	if e != nil || !st.Mode().IsRegular() || st.Mode().Perm()&0077 != 0 || st.Size() > 256*1024 {
		return ErrRegistry
	}
	b := make([]byte, st.Size())
	if _, e = f.ReadAt(b, 0); e != nil {
		return ErrRegistry
	}
	var version struct {
		Version int `json:"version"`
	}
	if json.Unmarshal(b, &version) != nil || version.Version != 1 {
		return ErrRegistry
	}
	if protocol.StrictJSON(b, value, 256*1024) != nil {
		return ErrRegistry
	}
	return nil
}
func (s Store) write(name string, value any) error {
	b, e := json.Marshal(value)
	if e != nil || len(b) > 256*1024 {
		return ErrRegistry
	}
	f, e := os.CreateTemp(s.Dir, ".actions-*")
	if e != nil {
		return ErrRegistry
	}
	defer os.Remove(f.Name())
	defer f.Close()
	if f.Chmod(0600) != nil {
		return ErrRegistry
	}
	if _, e = f.Write(b); e != nil {
		return ErrRegistry
	}
	if f.Sync() != nil || f.Close() != nil {
		return ErrRegistry
	}
	if os.Rename(f.Name(), filepath.Join(s.Dir, name)) != nil {
		return ErrRegistry
	}
	dir, e := os.Open(s.Dir)
	if e != nil {
		return ErrRegistry
	}
	defer dir.Close()
	return dir.Sync()
}
func (s Store) Read() (Registry, error) {
	r := Registry{Version: 1, Actions: []Definition{}, Grants: map[string][]string{}}
	e := s.locked(func() error {
		if e := s.read("actions.json", &r, true); e != nil {
			return e
		}
		return r.validate()
	})
	return r, e
}
func (s Store) Change(fn func(*Registry) error) error {
	return s.locked(func() error {
		r := Registry{Version: 1, Actions: []Definition{}, Grants: map[string][]string{}}
		if e := s.read("actions.json", &r, true); e != nil {
			return e
		}
		if r.validate() != nil {
			return ErrRegistry
		}
		if e := fn(&r); e != nil {
			return e
		}
		if r.validate() != nil {
			return ErrRegistry
		}
		return s.write("actions.json", r)
	})
}
func (s Store) Put(d Definition, replace bool) error {
	return s.Change(func(r *Registry) error {
		if d.Validate() != nil {
			return ErrRegistry
		}
		for i, old := range r.Actions {
			if old.ID == d.ID {
				if !replace {
					return errors.New("duplicate action ID")
				}
				a, b := old, d
				a.Name = b.Name
				a.Description = b.Description
				a.Icon = b.Icon
				a.Enabled = b.Enabled
				if !reflect.DeepEqual(a, b) {
					for client, g := range r.Grants {
						r.Grants[client] = without(g, d.ID)
					}
				}
				r.Actions[i] = d
				return nil
			}
		}
		if replace {
			return errors.New("action not found")
		}
		r.Actions = append(r.Actions, d)
		return nil
	})
}
func without(ids []string, id string) []string {
	out := []string{}
	for _, v := range ids {
		if v != id {
			out = append(out, v)
		}
	}
	return out
}
func (s Store) Remove(id string) error {
	return s.Change(func(r *Registry) error {
		for i, d := range r.Actions {
			if d.ID == id {
				r.Actions = append(r.Actions[:i], r.Actions[i+1:]...)
				for c, g := range r.Grants {
					r.Grants[c] = without(g, id)
				}
				return nil
			}
		}
		return errors.New("action not found")
	})
}
func (s Store) Grant(client, id string, allow bool) error {
	return s.Change(func(r *Registry) error {
		found := false
		for _, d := range r.Actions {
			if d.ID == id {
				found = true
			}
		}
		if !found {
			return errors.New("action not found")
		}
		g := without(r.Grants[client], id)
		if allow {
			g = append(g, id)
		}
		if len(g) == 0 {
			delete(r.Grants, client)
		} else {
			r.Grants[client] = g
		}
		return nil
	})
}
func (s Store) Allowed(client, id string) bool {
	r, e := s.Read()
	if e != nil {
		return false
	}
	for _, v := range r.Grants[client] {
		if v == id {
			return true
		}
	}
	return false
}
