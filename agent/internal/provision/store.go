// Package provision manages user-owned certificates and revocable token hashes.
package provision

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"encoding/pem"
	"errors"
	"io"
	"math/big"
	"net"
	"os"
	"path/filepath"
	"strings"
	"syscall"
	"time"
	"unicode"

	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/config"
)

var ErrStore = errors.New("agent state is missing, unsafe or invalid; check ownership/permissions or initialize it locally")

type Settings struct {
	ID         string   `json:"id"`
	AlsoListen []string `json:"alsoListen,omitempty"`
	Name       string   `json:"name"`
	Listen     string   `json:"listen"`
	Interface  string   `json:"networkInterface,omitempty"`
}

func (c Settings) Addresses() []string { return append([]string{c.Listen}, c.AlsoListen...) }
func (c Settings) valid() bool {
	if len(c.AlsoListen) > 3 || len(c.Interface) > 64 || strings.ContainsFunc(c.Interface, func(r rune) bool { return unicode.IsControl(r) || unicode.IsSpace(r) }) {
		return false
	}
	seen := map[string]bool{}
	for _, address := range c.Addresses() {
		if (config.Config{Name: c.Name, ListenAddress: address}).Validate() != nil || seen[address] {
			return false
		}
		seen[address] = true
	}
	return true
}

type Store struct{ Dir string }

func Default() Store {
	root := os.Getenv("XDG_CONFIG_HOME")
	if root == "" {
		h, _ := os.UserHomeDir()
		root = filepath.Join(h, ".config")
	}
	return Store{filepath.Join(root, "deckline")}
}
func private(path string, dir bool) error {
	f, e := os.Lstat(path)
	if e != nil || f.Mode()&os.ModeSymlink != 0 || f.IsDir() != dir || (!dir && !f.Mode().IsRegular()) || f.Mode().Perm()&0077 != 0 {
		return ErrStore
	}
	st, ok := f.Sys().(*syscall.Stat_t)
	if !ok || int(st.Uid) != os.Getuid() {
		return ErrStore
	}
	return nil
}
func (s Store) read(name string) ([]byte, error) {
	if private(s.Dir, true) != nil {
		return nil, ErrStore
	}
	p := filepath.Join(s.Dir, name)
	if private(p, false) != nil {
		return nil, ErrStore
	}
	f, e := os.Open(p)
	if e != nil {
		return nil, ErrStore
	}
	defer f.Close()
	b, e := io.ReadAll(io.LimitReader(f, 16385))
	if e != nil || len(b) > 16384 {
		return nil, ErrStore
	}
	return b, nil
}
func (s Store) write(name string, b []byte) error {
	if private(s.Dir, true) != nil {
		return ErrStore
	}
	tmp, e := os.CreateTemp(s.Dir, ".update-")
	if e != nil {
		return ErrStore
	}
	p := tmp.Name()
	defer os.Remove(p)
	if tmp.Chmod(0600) != nil {
		tmp.Close()
		return ErrStore
	}
	_, e = tmp.Write(b)
	if e == nil {
		e = tmp.Sync()
	}
	ce := tmp.Close()
	if e != nil || ce != nil {
		return ErrStore
	}
	if e = os.Rename(p, filepath.Join(s.Dir, name)); e != nil {
		return ErrStore
	}
	dir, e := os.Open(s.Dir)
	if e != nil {
		return ErrStore
	}
	defer dir.Close()
	return dir.Sync()
}
func (s Store) Load() (Settings, error) {
	var c Settings
	b, e := s.read("agent.json")
	if e != nil {
		return c, e
	}
	if json.Unmarshal(b, &c) != nil || len(c.ID) != 32 || !c.valid() {
		return Settings{}, ErrStore
	}
	return c, nil
}
func (s Store) Initialize(c Settings) (string, error) {
	if !c.valid() {
		return "", ErrStore
	}
	if _, e := os.Lstat(s.Dir); e == nil {
		return "", errors.New("state directory already exists; initialization will not overwrite it")
	}
	if e := os.MkdirAll(s.Dir, 0700); e != nil {
		return "", ErrStore
	}
	if private(s.Dir, true) != nil {
		return "", ErrStore
	}
	id := make([]byte, 16)
	if _, e := rand.Read(id); e != nil {
		return "", ErrStore
	}
	c.ID = hex.EncodeToString(id)
	if e := s.issueCertificate(c); e != nil {
		return "", e
	}
	return s.Rotate()
}
func (s Store) Rotate() (string, error) {
	if _, e := s.Load(); e != nil {
		return "", e
	}
	b := make([]byte, 32)
	if _, e := rand.Read(b); e != nil {
		return "", ErrStore
	}
	token := base64.RawURLEncoding.EncodeToString(b)
	sum := sha256.Sum256([]byte(token))
	if e := s.write("token.sha256", []byte(hex.EncodeToString(sum[:]))); e != nil {
		return "", e
	}
	return token, nil
}
func (s Store) Revoke() error {
	if _, e := s.Load(); e != nil {
		return e
	}
	return s.write("token.sha256", []byte("revoked"))
}
func (s Store) Authorized(token string) bool {
	if s.authorizedClient(token) {
		return true
	}
	b, e := s.read("token.sha256")
	if e != nil {
		return false
	}
	expected, e := hex.DecodeString(strings.TrimSpace(string(b)))
	if e != nil || len(expected) != 32 {
		return false
	}
	actual := sha256.Sum256([]byte(token))
	return subtle.ConstantTimeCompare(expected, actual[:]) == 1 && len(token) == 43
}
func (s Store) Fingerprint() (string, error) {
	b, e := s.read("certificate.pem")
	if e != nil {
		return "", e
	}
	p, _ := pem.Decode(b)
	if p == nil {
		return "", ErrStore
	}
	cert, e := x509.ParseCertificate(p.Bytes)
	if e != nil {
		return "", ErrStore
	}
	sum := sha256.Sum256(cert.Raw)
	return strings.ToUpper(hex.EncodeToString(sum[:])), nil
}
func (s Store) TLSFiles() (string, string, error) {
	for _, name := range []string{"certificate.pem", "key.pem"} {
		if _, e := s.read(name); e != nil {
			return "", "", e
		}
	}
	return filepath.Join(s.Dir, "certificate.pem"), filepath.Join(s.Dir, "key.pem"), nil
}

// Reconfigure preserves the opaque installation identity and client hashes. It explicitly
// replaces TLS trust; Android clients must re-pair. The running agent must be stopped first.
func (s Store) Reconfigure(c Settings) error {
	old, e := s.Load()
	if e != nil {
		return e
	}
	if !c.valid() {
		return ErrStore
	}
	f, e := os.OpenFile(filepath.Join(s.Dir, "serve.lock"), os.O_CREATE|os.O_RDWR|syscall.O_NOFOLLOW, 0600)
	if e != nil {
		return ErrStore
	}
	defer f.Close()
	if syscall.Flock(int(f.Fd()), syscall.LOCK_EX|syscall.LOCK_NB) != nil {
		return errors.New("stop the agent before changing endpoints/certificate")
	}
	defer syscall.Flock(int(f.Fd()), syscall.LOCK_UN)
	c.ID = old.ID
	return s.issueCertificate(c)
}
func (s Store) issueCertificate(c Settings) error {
	host, _, _ := net.SplitHostPort(c.Listen)
	ip := net.ParseIP(host)
	key, e := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if e != nil {
		return ErrStore
	}
	serial, e := rand.Int(rand.Reader, new(big.Int).Lsh(big.NewInt(1), 128))
	if e != nil {
		return ErrStore
	}
	cert := &x509.Certificate{SerialNumber: serial, Subject: pkix.Name{CommonName: c.Name}, NotBefore: time.Now().Add(-5 * time.Minute), NotAfter: time.Now().AddDate(1, 0, 0), KeyUsage: x509.KeyUsageDigitalSignature | x509.KeyUsageCertSign, ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth}, IsCA: true, BasicConstraintsValid: true, DNSNames: []string{"localhost"}, IPAddresses: []net.IP{net.ParseIP("127.0.0.1"), net.ParseIP("::1")}}
	if ip != nil && !ip.IsLoopback() {
		cert.IPAddresses = append(cert.IPAddresses, ip)
	}
	for _, address := range c.AlsoListen {
		h, _, _ := net.SplitHostPort(address)
		if extra := net.ParseIP(h); extra != nil {
			cert.IPAddresses = append(cert.IPAddresses, extra)
		}
	}
	der, e := x509.CreateCertificate(rand.Reader, cert, cert, &key.PublicKey, key)
	if e != nil {
		return ErrStore
	}
	kb, e := x509.MarshalPKCS8PrivateKey(key)
	if e != nil {
		return ErrStore
	}
	cfg, _ := json.MarshalIndent(c, "", "  ")
	for name, b := range map[string][]byte{"agent.json": cfg, "certificate.pem": pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der}), "key.pem": pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: kb})} {
		if e = s.write(name, b); e != nil {
			return e
		}
	}
	return nil
}
