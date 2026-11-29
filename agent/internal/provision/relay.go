package provision

import (
	"bytes"
	"compress/zlib"
	"encoding/base64"
	"encoding/json"
	"errors"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/broker"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/connector"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/protocol"
	"os"
	"path/filepath"
	"syscall"
)

type RelaySettings struct {
	Registration protocol.Registration `json:"registration"`
	Destination  string                `json:"destination"`
	Disabled     bool                  `json:"disabled,omitempty"`
}
type PairRelay struct {
	URL       string `json:"url"`
	Route     string `json:"route"`
	Admission string `json:"admission"`
}

func (s Store) Relay() (*RelaySettings, error) {
	if _, e := os.Lstat(filepath.Join(s.Dir, "relay.json")); os.IsNotExist(e) {
		return nil, nil
	}
	b, e := s.read("relay.json")
	if e != nil {
		return nil, e
	}
	var c RelaySettings
	if protocol.StrictJSON(b, &c, 16384) != nil {
		return nil, ErrStore
	}
	settings, e := s.Load()
	if e != nil {
		return nil, e
	}
	if (connector.Connector{Registration: c.Registration, Destination: c.Destination, Allowed: settings.Addresses()}).Validate() != nil {
		return nil, ErrStore
	}
	return &c, nil
}
func (s Store) ConfigureRelay(bundle, destination string) error {
	settings, e := s.Load()
	if e != nil {
		return e
	}
	f, e := os.OpenFile(filepath.Join(s.Dir, "serve.lock"), os.O_CREATE|os.O_RDWR|syscall.O_NOFOLLOW, 0600)
	if e != nil {
		return ErrStore
	}
	defer f.Close()
	if syscall.Flock(int(f.Fd()), syscall.LOCK_EX|syscall.LOCK_NB) != nil {
		return errors.New("stop the agent before configuring relay connectivity")
	}
	defer syscall.Flock(int(f.Fd()), syscall.LOCK_UN)
	b, e := broker.ReadPrivate(bundle, 4096)
	if e != nil {
		return e
	}
	var reg protocol.Registration
	if protocol.StrictJSON(b, &reg, 4096) != nil || reg.Validate() != nil {
		return ErrStore
	}
	c := RelaySettings{Registration: reg, Destination: destination}
	if e = (connector.Connector{Registration: reg, Destination: destination, Allowed: settings.Addresses()}).Validate(); e != nil {
		return e
	}
	b, _ = json.Marshal(c)
	return s.write("relay.json", b)
}
func (s Store) RelayPairing(p Pairing, directOnly bool) (Pairing, error) {
	c, e := s.Relay()
	if e != nil {
		return p, e
	}
	if c != nil && !c.Disabled && !directOnly {
		p.Version = 2
		p.TLSEndpoint = p.Endpoints[0].URL
		p.Relay = &PairRelay{c.Registration.URL, c.Registration.Route, c.Registration.Admission}
	}
	return p, nil
}
func EncodePairing(p Pairing) (string, error) {
	b, e := json.Marshal(p)
	if e != nil || len(b) > 4096 {
		return "", ErrStore
	}
	if p.Version == 1 {
		return string(b), nil
	}
	var out bytes.Buffer
	w := zlib.NewWriter(&out)
	if _, e = w.Write(b); e != nil {
		return "", e
	}
	if e = w.Close(); e != nil {
		return "", e
	}
	text := "DLP2:" + base64.RawURLEncoding.EncodeToString(out.Bytes())
	if len(text) > 4096 {
		return "", ErrStore
	}
	return text, nil
}
