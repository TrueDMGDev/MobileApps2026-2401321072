// Package config validates local startup options. M0 does not open a listener.
package config

import (
	"fmt"
	"net/netip"
	"strings"
	"unicode"
	"unicode/utf8"
)

// Config contains nonsecret options only. Credentials and action definitions are not part of M0.
type Config struct {
	Name          string
	ListenAddress string
}

func Default() Config {
	return Config{Name: "Deckline", ListenAddress: "127.0.0.1:8765"}
}

// Validate is deterministic: numeric addresses only, with no DNS or network access.
// A LAN address must be selected explicitly; wildcard listeners are never accepted.
func (c Config) Validate() error {
	name := strings.TrimSpace(c.Name)
	if name == "" || name != c.Name || !utf8.ValidString(name) || utf8.RuneCountInString(name) > 64 {
		return fmt.Errorf("name must contain 1–64 characters without surrounding whitespace")
	}
	for _, char := range name {
		if unicode.IsControl(char) {
			return fmt.Errorf("name must not contain control characters")
		}
	}
	address, err := netip.ParseAddrPort(c.ListenAddress)
	if err != nil || address.Port() == 0 {
		return fmt.Errorf("listen must be a numeric IP address and a port from 1 to 65535")
	}
	ip := address.Addr().Unmap()
	if ip.IsUnspecified() || ip.IsMulticast() || ip == netip.MustParseAddr("255.255.255.255") {
		return fmt.Errorf("listen must be a specific unicast or loopback address")
	}
	return nil
}
