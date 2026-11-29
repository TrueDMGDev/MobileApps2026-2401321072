package provision

import (
	"crypto/x509"
	"encoding/pem"
	"os"
	"path/filepath"
	"testing"
)

func TestProvisionRotationRevocationPermissions(t *testing.T) {
	s := Store{filepath.Join(t.TempDir(), "state")}
	token, e := s.Initialize(Settings{Name: "Fixture", Listen: "127.0.0.1:8443"})
	if e != nil {
		t.Fatal(e)
	}
	if len(token) != 43 || !s.Authorized(token) || s.Authorized("wrong") {
		t.Fatal("token")
	}
	if _, e := s.Initialize(Settings{Name: "Overwrite", Listen: "127.0.0.1:8443"}); e == nil {
		t.Fatal("overwrite")
	}
	next, e := s.Rotate()
	if e != nil || next == token || s.Authorized(token) || !s.Authorized(next) {
		t.Fatal("rotation")
	}
	if e := s.Revoke(); e != nil || s.Authorized(next) {
		t.Fatal("revocation")
	}
	fp, e := s.Fingerprint()
	if e != nil || len(fp) != 64 {
		t.Fatal("fingerprint")
	}
	b, _ := s.read("certificate.pem")
	p, _ := pem.Decode(b)
	c, _ := x509.ParseCertificate(p.Bytes)
	if c.VerifyHostname("127.0.0.1") != nil || c.VerifyHostname("192.0.2.1") == nil {
		t.Fatal("SAN")
	}
	for _, name := range []string{"agent.json", "key.pem", "certificate.pem", "token.sha256"} {
		st, _ := os.Stat(filepath.Join(s.Dir, name))
		if st.Mode().Perm() != 0600 {
			t.Fatal("private permissions")
		}
	}
	os.Chmod(filepath.Join(s.Dir, "key.pem"), 0644)
	if _, _, e := s.TLSFiles(); e == nil {
		t.Fatal("unsafe key")
	}
	os.Remove(filepath.Join(s.Dir, "token.sha256"))
	os.Symlink("agent.json", filepath.Join(s.Dir, "token.sha256"))
	if s.Authorized(next) {
		t.Fatal("symlink accepted")
	}
}
