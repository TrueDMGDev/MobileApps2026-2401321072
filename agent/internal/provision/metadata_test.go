package provision

import (
	"bytes"
	"crypto/x509"
	"encoding/json"
	"encoding/pem"
	"path/filepath"
	"testing"
	"time"
)

func TestOrdinaryNameMetadataPropagationAndNonDestructiveRename(t *testing.T) {
	// Synthetic metadata only: never read an operating-system credential source.
	const sentinel = "SYNTHETIC-NOT-A-REAL-PASSWORD"
	s := Store{Dir: filepath.Join(t.TempDir(), "agent")}
	if e := s.SetupLocal(Settings{Name: sentinel, Listen: "127.0.0.1:8765"}); e != nil {
		t.Fatal(e)
	}
	c, _ := s.Load()
	certificate, _ := s.read("certificate.pem")
	block, _ := pem.Decode(certificate)
	cert, e := x509.ParseCertificate(block.Bytes)
	if e != nil {
		t.Fatal(e)
	}
	if c.Name != sentinel || cert.Subject.CommonName != sentinel {
		t.Fatal("configured name source")
	}
	p, e := s.CreatePairing("", time.Now())
	if e != nil || p.Name != sentinel {
		t.Fatal("QR did not use configured name")
	}
	issued, e := s.Enroll(EnrollmentRequest{AgentID: p.AgentID, SessionID: p.SessionID, Secret: p.Secret, ClientName: "Synthetic phone"}, time.Now())
	if e != nil {
		t.Fatal(e)
	}
	response, _ := json.Marshal(issued)
	if bytes.Contains(response, []byte(sentinel)) {
		t.Fatal("enrollment response unexpectedly carries computer name")
	}
	c.Name = "Corrected synthetic desktop"
	if e = s.UpdateSettings(c); e != nil {
		t.Fatal(e)
	}
	current, _ := s.Load()
	after, _ := s.read("certificate.pem")
	if current.ID != c.ID || !bytes.Equal(certificate, after) || !s.Authorized(issued.Token) {
		t.Fatal("rename changed identity, certificate or client")
	}
	p, e = s.CreatePairing("", time.Now())
	if e != nil || p.Name != c.Name {
		t.Fatal("new QR did not use corrected name")
	}
	// The initial name remains in the preserved certificate CN. It is ordinary
	// public metadata, so correcting a name cannot undo an accidental disclosure.
}
