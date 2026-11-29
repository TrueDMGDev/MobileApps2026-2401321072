// Package enrollment redeems operator invitations over normally verified HTTPS.
package enrollment

import (
	"bytes"
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"errors"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/protocol"
	"io"
	"net"
	"net/http"
	"time"
)

var ErrDenied = errors.New("relay authorization denied; invitation expired, canceled, redeemed by another agent, or registry full")
var ErrRedirect = errors.New("relay redirect rejected; credentials were not forwarded")
var ErrTLS = errors.New("relay TLS certificate validation failed; check the relay hostname, certificate and system clock")
var ErrDNS = errors.New("relay DNS lookup failed; check the hostname and network")
var ErrReachability = errors.New("relay unreachable; check routing, VPN, proxy and service availability, then retry with --resume")
var ErrLimited = errors.New("relay temporarily busy or rate limited; wait before retrying with --resume")

func Classify(e error) error {
	if errors.Is(e, ErrRedirect) {
		return ErrRedirect
	}
	var cert *tls.CertificateVerificationError
	var unknown x509.UnknownAuthorityError
	var hostname x509.HostnameError
	if errors.As(e, &cert) || errors.As(e, &unknown) || errors.As(e, &hostname) {
		return ErrTLS
	}
	var dns *net.DNSError
	if errors.As(e, &dns) {
		return ErrDNS
	}
	return ErrReachability
}
func Client() *http.Client {
	return &http.Client{Timeout: 10 * time.Second, CheckRedirect: func(*http.Request, []*http.Request) error { return ErrRedirect }, Transport: &http.Transport{Proxy: http.ProxyFromEnvironment, DialContext: (&net.Dialer{Timeout: 4 * time.Second}).DialContext, TLSClientConfig: &tls.Config{MinVersion: tls.VersionTLS12}, TLSHandshakeTimeout: 4 * time.Second, ResponseHeaderTimeout: 5 * time.Second, MaxResponseHeaderBytes: 8192, MaxConnsPerHost: 2}}
}

// supplied is for controlled CA test fixtures, not a production trust bypass.
func Redeem(ctx context.Context, i protocol.Invitation, recovery string, supplied *http.Client) (protocol.Registration, error) {
	var reg protocol.Registration
	if i.Validate() != nil || !protocol.Token(recovery) || recovery == i.Token {
		return reg, protocol.ErrInvalid
	}
	client := Client()
	if supplied != nil {
		*client = *supplied
		client.Timeout = 10 * time.Second
		client.CheckRedirect = func(*http.Request, []*http.Request) error { return ErrRedirect }
	}
	defer client.CloseIdleConnections()
	q := protocol.Redemption{Version: 1, Origin: i.Origin, ID: i.ID, Token: i.Token, Recovery: recovery}
	b, _ := json.Marshal(q)
	r, _ := http.NewRequestWithContext(ctx, "POST", i.Origin+protocol.RedeemPath, bytes.NewReader(b))
	r.Header.Set("Content-Type", "application/json")
	response, e := client.Do(r)
	if e != nil {
		return reg, Classify(e)
	}
	defer response.Body.Close()
	switch response.StatusCode {
	case http.StatusOK:
	case 301, 302, 303, 307, 308:
		return reg, ErrRedirect
	case 429, 503:
		return reg, ErrLimited
	default:
		return reg, ErrDenied
	}
	b, e = io.ReadAll(io.LimitReader(response.Body, 4097))
	var receipt protocol.Receipt
	if e != nil || protocol.StrictJSON(b, &receipt, 4096) != nil {
		return reg, protocol.ErrInvalid
	}
	return receipt.Open(recovery, i.Origin, i.ID)
}
