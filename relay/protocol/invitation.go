package protocol

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"net"
	"net/netip"
	"net/url"
	"strconv"
	"strings"
)

const RedeemPath = "/relay/v1/invitations/redeem"

// CanonicalOrigin deliberately excludes URL credentials, paths, Unicode lookalikes,
// zones, encoded hosts, empty ports and ambiguous trailing dots.
func CanonicalOrigin(raw string) (string, error) {
	if strings.ContainsAny(raw, "#\\") {
		return "", ErrInvalid
	}
	u, e := url.Parse(raw)
	if e != nil || u.Scheme != "https" || u.User != nil || u.Host == "" || u.Opaque != "" || u.RawQuery != "" || u.ForceQuery || u.Fragment != "" || u.RawFragment != "" || u.RawPath != "" || (u.Path != "" && u.Path != "/") {
		return "", ErrInvalid
	}
	host := strings.ToLower(u.Hostname())
	if ip, e := netip.ParseAddr(host); e == nil {
		if ip.Zone() != "" || ip.IsUnspecified() || ip.IsMulticast() {
			return "", ErrInvalid
		}
		host = ip.String()
	} else {
		if len(host) > 253 || host == "" {
			return "", ErrInvalid
		}
		for _, label := range strings.Split(host, ".") {
			if len(label) < 1 || len(label) > 63 || label[0] == '-' || label[len(label)-1] == '-' {
				return "", ErrInvalid
			}
			for _, c := range label {
				if !(c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '-') {
					return "", ErrInvalid
				}
			}
		}
	}
	port := u.Port()
	if strings.HasSuffix(u.Host, ":") {
		return "", ErrInvalid
	}
	if port != "" {
		n, err := strconv.Atoi(port)
		if err != nil || n < 1 || n > 65535 || strconv.Itoa(n) != port {
			return "", ErrInvalid
		}
		if n == 443 {
			port = ""
		}
	}
	if port != "" {
		host = net.JoinHostPort(host, port)
	} else if strings.Contains(host, ":") {
		host = "[" + host + "]"
	}
	return "https://" + host, nil
}

type Invitation struct {
	Version   int    `json:"version"`
	Origin    string `json:"origin"`
	ID        string `json:"id"`
	Token     string `json:"token"`
	ExpiresAt int64  `json:"expiresAt"`
}

func (i Invitation) Validate() error {
	o, e := CanonicalOrigin(i.Origin)
	if e != nil || o != i.Origin || i.Version != 1 || !Route(i.ID) || !Token(i.Token) || i.ExpiresAt <= 0 {
		return ErrInvalid
	}
	return nil
}
func (i Invitation) Encode() (string, error) {
	if e := i.Validate(); e != nil {
		return "", e
	}
	b, e := json.Marshal(i)
	return "DLI1:" + base64.RawURLEncoding.EncodeToString(b), e
}
func ParseInvitation(raw string) (Invitation, error) {
	var i Invitation
	if len(raw) > 2048 || !strings.HasPrefix(raw, "DLI1:") {
		return i, ErrInvalid
	}
	b, e := base64.RawURLEncoding.Strict().DecodeString(strings.TrimPrefix(raw, "DLI1:"))
	if e != nil || StrictJSON(b, &i, 1536) != nil || i.Validate() != nil {
		return Invitation{}, ErrInvalid
	}
	return i, nil
}

// Recovery is an independent, client-generated 256-bit secret, never part of an
// invitation. Persist it before sending. A spent invitation alone cannot recover.
type Redemption struct {
	Version  int    `json:"version"`
	Origin   string `json:"origin"`
	ID       string `json:"id"`
	Token    string `json:"token"`
	Recovery string `json:"recovery"`
}
type Receipt struct {
	Version int    `json:"version"`
	Sealed  string `json:"sealed"`
}

func recoveryCipher(key string) (cipher.AEAD, error) {
	if !Token(key) {
		return nil, ErrInvalid
	}
	sum := sha256.Sum256([]byte("Deckline invitation recovery v1|" + key))
	b, e := aes.NewCipher(sum[:])
	if e != nil {
		return nil, e
	}
	return cipher.NewGCM(b)
}
func SealRegistration(reg Registration, recovery, id string) (Receipt, error) {
	a, e := recoveryCipher(recovery)
	if e != nil {
		return Receipt{}, e
	}
	n := make([]byte, a.NonceSize())
	if _, e = rand.Read(n); e != nil {
		return Receipt{}, e
	}
	b, _ := json.Marshal(reg)
	sealed := a.Seal(n, n, b, []byte(reg.URL+"|"+id))
	return Receipt{1, base64.RawURLEncoding.EncodeToString(sealed)}, nil
}
func (r Receipt) Open(recovery, origin, id string) (Registration, error) {
	var reg Registration
	a, e := recoveryCipher(recovery)
	if e != nil {
		return reg, e
	}
	b, e := base64.RawURLEncoding.Strict().DecodeString(r.Sealed)
	if e != nil || r.Version != 1 || len(b) < a.NonceSize()+a.Overhead() || len(b) > 4096 {
		return reg, ErrInvalid
	}
	plain, e := a.Open(nil, b[:a.NonceSize()], b[a.NonceSize():], []byte(origin+"|"+id))
	if e != nil || StrictJSON(plain, &reg, 2048) != nil || reg.Validate() != nil || reg.URL != origin {
		return Registration{}, ErrInvalid
	}
	return reg, nil
}
