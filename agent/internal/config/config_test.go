package config

import (
	"strings"
	"testing"
)

func TestDefaultIsValidAndLoopbackOnly(t *testing.T) {
	cfg := Default()
	if err := cfg.Validate(); err != nil {
		t.Fatal(err)
	}
	if cfg.ListenAddress != "127.0.0.1:8765" {
		t.Fatalf("unsafe default address: %s", cfg.ListenAddress)
	}
}

func TestValidation(t *testing.T) {
	tests := []struct {
		name  string
		cfg   Config
		valid bool
	}{
		{"IPv4 loopback", Config{"Deckline", "127.0.0.1:8765"}, true},
		{"IPv6 loopback", Config{"Deckline", "[::1]:8765"}, true},
		{"explicit LAN", Config{"My PC", "192.168.1.20:443"}, true},
		{"IPv6 LAN", Config{"PC", "[fd00::1]:65535"}, true},
		{"unicode name", Config{"Компютър", "127.0.0.1:1"}, true},
		{"max name", Config{strings.Repeat("a", 64), "127.0.0.1:1"}, true},
		{"empty name", Config{"", "127.0.0.1:8765"}, false},
		{"whitespace name", Config{"  ", "127.0.0.1:8765"}, false},
		{"padded name", Config{" PC", "127.0.0.1:8765"}, false},
		{"long name", Config{strings.Repeat("a", 65), "127.0.0.1:8765"}, false},
		{"control character", Config{"PC\n", "127.0.0.1:8765"}, false},
		{"embedded control", Config{"P\x00C", "127.0.0.1:8765"}, false},
		{"invalid UTF8", Config{string([]byte{0xff}), "127.0.0.1:8765"}, false},
		{"IPv4 wildcard", Config{"PC", "0.0.0.0:8765"}, false},
		{"IPv6 wildcard", Config{"PC", "[::]:8765"}, false},
		{"mapped wildcard", Config{"PC", "[::ffff:0.0.0.0]:8765"}, false},
		{"IPv4 multicast", Config{"PC", "224.0.0.1:8765"}, false},
		{"IPv6 multicast", Config{"PC", "[ff02::1]:8765"}, false},
		{"broadcast", Config{"PC", "255.255.255.255:8765"}, false},
		{"hostname", Config{"PC", "localhost:8765"}, false},
		{"missing address", Config{"PC", ":8765"}, false},
		{"missing port", Config{"PC", "127.0.0.1"}, false},
		{"zero port", Config{"PC", "127.0.0.1:0"}, false},
		{"negative port", Config{"PC", "127.0.0.1:-1"}, false},
		{"large port", Config{"PC", "127.0.0.1:65536"}, false},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			err := test.cfg.Validate()
			if (err == nil) != test.valid {
				t.Fatalf("Validate() = %v, want valid=%v", err, test.valid)
			}
		})
	}
}
