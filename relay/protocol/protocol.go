// Package protocol defines the versioned outer relay protocol, not the inner Deckline API.
package protocol

import (
	"bytes"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"net/url"
	"regexp"
	"strings"
)

const Version = 1
const MaxMessage = 16 * 1024

var ErrInvalid = errors.New("invalid relay protocol data")
var routePattern = regexp.MustCompile(`^[A-Za-z0-9_-]{22}$`)
var tokenPattern = regexp.MustCompile(`^[A-Za-z0-9_-]{43}$`)

func Route(s string) bool { return routePattern.MatchString(s) }
func Token(s string) bool { return tokenPattern.MatchString(s) }
func Random(n int) string {
	b := make([]byte, n)
	if _, e := rand.Read(b); e != nil {
		panic(e)
	}
	return base64.RawURLEncoding.EncodeToString(b)
}
func PublicURL(s string) error {
	u, e := url.Parse(s)
	if e != nil || u.Scheme != "https" || u.Hostname() == "" || u.User != nil || u.RawQuery != "" || u.Fragment != "" || (u.Path != "" && u.Path != "/") || u.RawPath != "" {
		return ErrInvalid
	}
	return nil
}
func WS(root, path string) string {
	return "wss" + strings.TrimSuffix(strings.TrimPrefix(root, "https"), "/") + path
}
func AgentPath(route string) string  { return "/relay/v1/routes/" + route + "/agent" }
func ClientPath(route string) string { return "/relay/v1/routes/" + route + "/client" }
func AttachPath(route, session string) string {
	return "/relay/v1/routes/" + route + "/sessions/" + session + "/agent"
}

type Open struct {
	Version   int    `json:"version"`
	Type      string `json:"type"`
	Session   string `json:"session"`
	Token     string `json:"token"`
	ExpiresAt int64  `json:"expiresAt"`
}

func (o Open) Validate() error {
	if o.Version != Version || o.Type != "open" || !Route(o.Session) || !Token(o.Token) || o.ExpiresAt <= 0 {
		return ErrInvalid
	}
	return nil
}

type Registration struct {
	Version    int    `json:"version"`
	URL        string `json:"url"`
	Route      string `json:"route"`
	AgentToken string `json:"agentToken"`
	Admission  string `json:"admission"`
}

func (r Registration) Validate() error {
	if r.Version != Version || PublicURL(r.URL) != nil || !Route(r.Route) || !Token(r.AgentToken) || !Token(r.Admission) || r.Admission == r.AgentToken {
		return ErrInvalid
	}
	return nil
}

// StrictJSON rejects duplicate keys at every depth, unknown fields and trailing values.
func StrictJSON(b []byte, out any, limit int) error {
	if len(b) > limit {
		return ErrInvalid
	}
	d := json.NewDecoder(bytes.NewReader(b))
	var walk func(int) error
	walk = func(depth int) error {
		if depth > 8 {
			return ErrInvalid
		}
		t, e := d.Token()
		if e != nil {
			return e
		}
		if delim, ok := t.(json.Delim); ok {
			switch delim {
			case '{':
				seen := map[string]bool{}
				for d.More() {
					k, e := d.Token()
					if e != nil {
						return e
					}
					s, ok := k.(string)
					if !ok || seen[s] {
						return ErrInvalid
					}
					seen[s] = true
					if e = walk(depth + 1); e != nil {
						return e
					}
				}
				t, e = d.Token()
				if e != nil || t != json.Delim('}') {
					return ErrInvalid
				}
			case '[':
				for d.More() {
					if e = walk(depth + 1); e != nil {
						return e
					}
				}
				t, e = d.Token()
				if e != nil || t != json.Delim(']') {
					return ErrInvalid
				}
			default:
				return ErrInvalid
			}
		}
		return nil
	}
	if walk(0) != nil {
		return ErrInvalid
	}
	if _, e := d.Token(); e != io.EOF {
		return ErrInvalid
	}
	d = json.NewDecoder(bytes.NewReader(b))
	d.DisallowUnknownFields()
	if d.Decode(out) != nil {
		return ErrInvalid
	}
	return nil
}
