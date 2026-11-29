// Opt-in loopback-only Android integration fixture. Never use its ephemeral test trust in production.
package main

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"fmt"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/broker"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/connector"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/enrollment"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/protocol"
	"github.com/coder/websocket"
	"math/big"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"os/signal"
	"path/filepath"
	"sync/atomic"
	"syscall"
	"time"
)

func certificate(host string) (tls.Certificate, []byte) {
	key, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	serial, _ := rand.Int(rand.Reader, new(big.Int).Lsh(big.NewInt(1), 128))
	c := x509.Certificate{SerialNumber: serial, Subject: pkix.Name{CommonName: host}, NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().Add(time.Hour), KeyUsage: x509.KeyUsageDigitalSignature | x509.KeyUsageCertSign, BasicConstraintsValid: true, IsCA: true, ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth}}
	if ip := net.ParseIP(host); ip != nil {
		c.IPAddresses = []net.IP{ip}
	} else {
		c.DNSNames = []string{host}
	}
	der, _ := x509.CreateCertificate(rand.Reader, &c, &c, &key.PublicKey, key)
	pk, _ := x509.MarshalPKCS8PrivateKey(key)
	pair, _ := tls.X509KeyPair(pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der}), pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: pk}))
	return pair, der
}
func main() {
	if len(os.Args) != 2 {
		fmt.Fprintln(os.Stderr, "Usage: testfixture NEW_PRIVATE_DIRECTORY")
		os.Exit(2)
	}
	dir := os.Args[1]
	if e := os.Mkdir(dir, 0700); e != nil {
		panic(e)
	}
	ctx, cancel := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer cancel()
	var enrollments atomic.Int64
	var operational atomic.Int64
	handler := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		if r.URL.Path == "/api/v1/enroll" {
			var q map[string]string
			json.NewDecoder(http.MaxBytesReader(w, r.Body, 2048)).Decode(&q)
			if q["secret"] != repeat("x", 43) || q["agentId"] != repeat("a", 32) || q["sessionId"] != repeat("s", 22) {
				w.WriteHeader(409)
				return
			}
			enrollments.Add(1)
			w.WriteHeader(201)
			json.NewEncoder(w).Encode(map[string]any{"agentId": repeat("a", 32), "clientId": repeat("c", 22), "token": repeat("t", 43), "enrolledAt": time.Now().UnixMilli()})
			return
		}
		if r.Header.Get("Authorization") != "Bearer "+repeat("t", 43) {
			w.WriteHeader(401)
			return
		}
		operational.Add(1)
		if r.URL.Path == "/api/v1/telemetry/stream" {
			c, e := websocket.Accept(w, r, nil)
			if e != nil {
				return
			}
			defer c.CloseNow()
			for i := 0; i < 3; i++ {
				sample := map[string]any{"type": "telemetry", "apiVersion": 1, "timestamp": time.Now().UTC().Format(time.RFC3339Nano), "cpuUsagePercent": 12.5, "memoryUsedBytes": 1024, "memoryTotalBytes": 2048, "gpus": []any{}, "fixture": "ciphertext-marker-not-plaintext"}
				b, _ := json.Marshal(sample)
				if c.Write(ctx, websocket.MessageText, b) != nil {
					return
				}
				time.Sleep(100 * time.Millisecond)
			}
			c.Read(ctx)
			return
		}
		json.NewEncoder(w).Encode(map[string]any{"id": repeat("a", 32), "name": "Production relay fixture", "version": "0.5.0", "apiVersion": 1, "os": "linux", "cpuModel": "Fixture", "capabilities": []string{"telemetry", "telemetry.stream"}, "gpus": []any{}})
	})
	inner, innerDer := certificate("agent.invalid")
	wrong, _ := certificate("agent.invalid")
	api := httptest.NewUnstartedServer(handler)
	api.TLS = &tls.Config{Certificates: []tls.Certificate{inner}, MinVersion: tls.VersionTLS12}
	api.StartTLS()
	defer api.Close()
	bad := httptest.NewUnstartedServer(handler)
	bad.TLS = &tls.Config{Certificates: []tls.Certificate{wrong}, MinVersion: tls.VersionTLS12}
	bad.StartTLS()
	defer bad.Close()
	cfg := broker.Default(dir)
	cfg.PublicURL = "https://127.0.0.1:18446"
	if e := broker.Initialize(cfg); e != nil {
		panic(e)
	}
	b, e := broker.New(ctx, cfg)
	if e != nil {
		panic(e)
	}
	defer b.Close()
	mux := http.NewServeMux()
	mux.Handle("/", b)
	mux.HandleFunc("/fixture-stats", func(w http.ResponseWriter, r *http.Request) {
		json.NewEncoder(w).Encode(map[string]any{"relay": b.Stats(), "enrollments": enrollments.Load(), "operational": operational.Load()})
	})
	outer, outerDer := certificate("127.0.0.1")
	roots := x509.NewCertPool()
	cert, _ := x509.ParseCertificate(outerDer)
	roots.AddCert(cert)
	client := &http.Client{Transport: &http.Transport{TLSClientConfig: &tls.Config{RootCAs: roots, MinVersion: tls.VersionTLS12}}}
	defer client.CloseIdleConnections()
	ln, e := net.Listen("tcp", "127.0.0.1:18446")
	if e != nil {
		panic(e)
	}
	server := &http.Server{Handler: mux, ReadHeaderTimeout: 5 * time.Second}
	go server.Serve(tls.NewListener(broker.LimitListener(ln, 32), &tls.Config{Certificates: []tls.Certificate{outer}, MinVersion: tls.VersionTLS12}))
	registrations := []protocol.Registration{}
	for _, destination := range []string{api.Listener.Addr().String(), bad.Listener.Addr().String()} {
		invitation, err := broker.Invite(cfg, "Isolated fixture", 5*time.Minute, time.Now())
		if err != nil {
			panic(err)
		}
		reg, err := enrollment.Redeem(ctx, invitation, protocol.Random(32), client)
		if err != nil {
			panic(err)
		}
		registrations = append(registrations, reg)
		go func() {
			_ = (connector.Connector{Registration: reg, Destination: destination, Allowed: []string{destination}, Client: client}).Run(ctx)
		}()
	}
	metadata := map[string]any{"innerDer": base64.StdEncoding.EncodeToString(innerDer), "outerDer": base64.StdEncoding.EncodeToString(outerDer), "route": registrations[0].Route, "admission": registrations[0].Admission, "wrongRoute": registrations[1].Route, "wrongAdmission": registrations[1].Admission}
	raw, _ := json.Marshal(metadata)
	os.WriteFile(filepath.Join(dir, "fixture.json"), raw, 0600)
	os.WriteFile(filepath.Join(dir, "outer.pem"), pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: outerDer}), 0600)
	fmt.Println("Loopback-only production broker/connector fixture ready; test metadata is private.")
	<-ctx.Done()
	b.Close()
	server.Close()
}
func repeat(s string, n int) string {
	out := ""
	for range n {
		out += s
	}
	return out
}
