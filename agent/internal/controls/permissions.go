package controls

import "github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/actions"

var Permissions = []string{"media.read", "media.control", "audio.read", "audio.output", "audio.stream", "audio.input", "audio.defaults"}

type Grant struct {
	Permission string `json:"permission"`
	Target     string `json:"target"`
}
type PermissionsFile struct {
	Version int                `json:"version"`
	Clients map[string][]Grant `json:"clients"`
}
type Policy struct{ Store actions.Store }

func validPermission(s string) bool {
	for _, p := range Permissions {
		if p == s {
			return true
		}
	}
	return false
}
func (f PermissionsFile) validate() error {
	if f.Version != 1 || f.Clients == nil || len(f.Clients) > 32 {
		return actions.ErrRegistry
	}
	for c, g := range f.Clients {
		if !ID.MatchString(c) || len(g) > 128 {
			return actions.ErrRegistry
		}
		seen := map[Grant]bool{}
		for _, v := range g {
			if !validPermission(v.Permission) || (v.Target != "*" && !ID.MatchString(v.Target)) || seen[v] {
				return actions.ErrRegistry
			}
			seen[v] = true
		}
	}
	return nil
}
func (p Policy) Read() (PermissionsFile, error) {
	f := PermissionsFile{1, map[string][]Grant{}}
	err := p.Store.PrivateJSON("controls-permissions.json", &f, nil)
	if err == nil {
		err = f.validate()
	}
	return f, err
}
func (p Policy) Grant(client, permission, target string, allow bool) error {
	f := PermissionsFile{1, map[string][]Grant{}}
	return p.Store.PrivateJSON("controls-permissions.json", &f, func() error {
		if err := f.validate(); err != nil {
			return err
		}
		if !ID.MatchString(client) || !validPermission(permission) || (target != "*" && !ID.MatchString(target)) {
			return Fault("invalid_request")
		}
		next := []Grant{}
		for _, g := range f.Clients[client] {
			if g.Permission != permission || g.Target != target {
				next = append(next, g)
			}
		}
		if allow {
			next = append(next, Grant{permission, target})
		}
		if len(next) == 0 {
			delete(f.Clients, client)
		} else {
			f.Clients[client] = next
		}
		return f.validate()
	})
}
func (p Policy) Allowed(client, permission, target string) bool {
	f, e := p.Read()
	if e != nil {
		return false
	}
	for _, g := range f.Clients[client] {
		if g.Permission == permission && (g.Target == "*" || g.Target == target) {
			return true
		}
	}
	return false
}

// Forget removes stale grants after independent credential revocation. Authentication
// already rejects the client if this best-effort local cleanup fails.
func (p Policy) Forget(client string) error {
	f := PermissionsFile{1, map[string][]Grant{}}
	return p.Store.PrivateJSON("controls-permissions.json", &f, func() error {
		if err := f.validate(); err != nil {
			return err
		}
		delete(f.Clients, client)
		return nil
	})
}
