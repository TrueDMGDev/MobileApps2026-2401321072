package broker

import (
	"encoding/json"
	"errors"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/protocol"
	"io"
	"net"
	"os"
	"path/filepath"
	"strconv"
)

type Config struct {
	Version           int    `json:"version"`
	Listen            string `json:"listen"`
	PublicURL         string `json:"publicUrl"`
	Mode              string `json:"mode"`
	Certificate       string `json:"certificate,omitempty"`
	PrivateKey        string `json:"privateKey,omitempty"`
	Registry          string `json:"registry"`
	MaxRegistrations  int    `json:"maxRegistrations"`
	MaxAgents         int    `json:"maxAgents"`
	MaxSessions       int    `json:"maxSessions"`
	PerRoute          int    `json:"perRoute"`
	RequestsPerMinute int    `json:"requestsPerMinute"`
	PendingSeconds    int    `json:"pendingSeconds"`
	IdleSeconds       int    `json:"idleSeconds"`
	BytesPerSecond    int    `json:"bytesPerSecond"`
	Log               string `json:"log"`
}

func Default(dir string) Config {
	return Config{Version: 1, Listen: "127.0.0.1:8787", PublicURL: "https://relay.example.invalid", Mode: "reverse-proxy", Registry: filepath.Join(dir, "registry.json"), MaxRegistrations: 64, MaxAgents: 32, MaxSessions: 64, PerRoute: 8, RequestsPerMinute: 30, PendingSeconds: 8, IdleSeconds: 60, BytesPerSecond: 262144, Log: "errors"}
}
func (c Config) Validate() error {
	host, port, e := net.SplitHostPort(c.Listen)
	number, portErr := strconv.Atoi(port)
	if e != nil || portErr != nil || number < 1 || number > 65535 || net.ParseIP(host) == nil || port == "0" || port == "" || protocol.PublicURL(c.PublicURL) != nil || c.Version != 1 || !filepath.IsAbs(c.Registry) {
		return errors.New("invalid relay address, URL, registry or version")
	}
	if c.Mode != "reverse-proxy" && c.Mode != "tls" {
		return errors.New("mode must be tls or reverse-proxy")
	}
	if c.Mode == "tls" && (c.Certificate == "" || c.PrivateKey == "") {
		return errors.New("TLS files required")
	}
	if c.Mode == "reverse-proxy" && (c.Certificate != "" || c.PrivateKey != "") {
		return errors.New("TLS files cannot be used in reverse-proxy mode")
	}
	if c.MaxRegistrations < 1 || c.MaxRegistrations > 1024 || c.MaxAgents < 1 || c.MaxAgents > 128 || c.MaxSessions < 1 || c.MaxSessions > 256 || c.PerRoute < 1 || c.PerRoute > 16 || c.PerRoute > c.MaxSessions || c.RequestsPerMinute < 1 || c.RequestsPerMinute > 120 || c.PendingSeconds < 1 || c.PendingSeconds > 15 || c.IdleSeconds < 10 || c.IdleSeconds > 120 || c.BytesPerSecond < 16384 || c.BytesPerSecond > 1048576 || c.Log != "errors" {
		return errors.New("invalid relay limits or log mode")
	}
	return nil
}
func ReadConfig(path string) (Config, error) {
	var c Config
	b, e := ReadPrivate(path, 16384)
	if e != nil {
		return c, e
	}
	if e = protocol.StrictJSON(b, &c, 16384); e != nil {
		return c, e
	}
	return c, c.Validate()
}
func WriteConfig(path string, c Config) error {
	if e := c.Validate(); e != nil {
		return e
	}
	b, _ := json.MarshalIndent(c, "", "  ")
	return WriteNew(path, b)
}
func ReadPrivate(path string, limit int) ([]byte, error) {
	s, e := os.Lstat(path)
	if e != nil {
		return nil, e
	}
	if !s.Mode().IsRegular() || s.Mode().Perm()&0077 != 0 || s.Size() > int64(limit) {
		return nil, errors.New("private regular file required")
	}
	f, e := os.OpenFile(path, os.O_RDONLY|noFollow, 0)
	if e != nil {
		return nil, e
	}
	defer f.Close()
	b, e := io.ReadAll(io.LimitReader(f, int64(limit+1)))
	if len(b) > limit {
		return nil, protocol.ErrInvalid
	}
	return b, e
}

func privateDir(dir string) error {
	s, e := os.Lstat(dir)
	if e != nil || !s.IsDir() || s.Mode().Perm()&0077 != 0 {
		return errors.New("private directory (0700) required")
	}
	return nil
}
func WriteNew(path string, b []byte) error {
	if e := privateDir(filepath.Dir(path)); e != nil {
		return e
	}
	f, e := os.OpenFile(path, os.O_CREATE|os.O_EXCL|os.O_WRONLY|noFollow, 0600)
	if e != nil {
		return e
	}
	ok := false
	defer func() {
		f.Close()
		if !ok {
			os.Remove(path)
		}
	}()
	if _, e = f.Write(b); e == nil {
		e = f.Sync()
	}
	ok = e == nil
	return e
}
