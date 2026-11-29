// deckline-relay is a regular-user opaque stream broker. Administration is local CLI only.
package main

import (
	"context"
	"flag"
	"fmt"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/broker"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/protocol"
	"io"
	"net"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"syscall"
	"time"
	"unsafe"
)

func main() { os.Exit(run(os.Args[1:], os.Stdout, os.Stderr)) }
func run(args []string, out, errOut io.Writer) int {
	if len(args) == 0 {
		fmt.Fprintln(out, "deckline-relay 0.5.1 protocol 1\nCommands: init, invite, invitations list/revoke, register, revoke, serve. Administration is local only.")
		return 0
	}
	op := args[0]
	if op == "invitations" {
		if len(args) < 2 {
			fmt.Fprintln(errOut, "Usage: invitations list|revoke --config FILE [--id ID]")
			return 2
		}
		op += " " + args[1]
		args = append([]string{op}, args[2:]...)
	}
	f := flag.NewFlagSet(args[0], flag.ContinueOnError)
	f.SetOutput(errOut)
	path := f.String("config", "", "private versioned JSON configuration")
	name := f.String("name", "", "operator registration label")
	bundle := f.String("out", "", "new private registration bundle file")
	route := f.String("route", "", "registration route to revoke")
	id := f.String("id", "", "nonsecret invitation ID to cancel; does not revoke a redeemed route")
	ttl := f.Duration("ttl", 5*time.Minute, "invitation lifetime: 30s to 15m")
	if err := f.Parse(args[1:]); err != nil {
		if err == flag.ErrHelp {
			return 0
		}
		return 2
	}
	if f.NArg() != 0 || *path == "" {
		fmt.Fprintln(errOut, "Provide --config /absolute/private/config.json; use COMMAND --help for options.")
		return 2
	}
	fail := func(e error) int { fmt.Fprintln(errOut, e); return 2 }
	if args[0] == "init" {
		dir := filepath.Dir(*path)
		if e := os.MkdirAll(dir, 0700); e != nil {
			return fail(e)
		}
		c := broker.Default(dir)
		if e := broker.WriteConfig(*path, c); e != nil {
			return fail(e)
		}
		if e := broker.Initialize(c); e != nil {
			return fail(e)
		}
		fmt.Fprintln(out, "Private configuration created. Edit publicUrl, listen and TLS/proxy mode before serving.")
		return 0
	}
	c, e := broker.ReadConfig(*path)
	if e != nil {
		return fail(e)
	}
	switch op {
	case "invite":
		// Prevent accidental logging of a live registration capability.
		if *bundle == "" {
			terminal, ok := out.(*os.File)
			if !ok {
				return fail(fmt.Errorf("use a private terminal or --out FILE for invitation output"))
			}
			var state syscall.Termios
			_, _, errno := syscall.Syscall(syscall.SYS_IOCTL, terminal.Fd(), syscall.TCGETS, uintptr(unsafe.Pointer(&state)))
			if errno != 0 {
				return fail(fmt.Errorf("use a private terminal or --out FILE"))
			}
		}
		i, err := broker.Invite(c, *name, *ttl, time.Now())
		if err != nil {
			return fail(err)
		}
		encoded, _ := i.Encode()
		if *bundle != "" {
			if err = broker.WriteNew(*bundle, []byte(encoded+"\n")); err != nil {
				_ = broker.RevokeInvitation(c, i.ID)
				return fail(err)
			}
			fmt.Fprintln(out, "Private invitation written. ID:", i.ID, "Expires:", time.UnixMilli(i.ExpiresAt).UTC().Format(time.RFC3339))
		} else {
			fmt.Fprintln(out, "Private single-use relay invitation; copy privately, never log or share publicly. Relay:", i.Origin)
			fmt.Fprintln(out, encoded)
		}
		return 0
	case "invitations list":
		r, err := broker.LoadRegistry(c.Registry, c.MaxRegistrations)
		if err != nil {
			return fail(err)
		}
		for _, i := range r.Invitations {
			state := "available"
			if i.RedeemedAt > 0 {
				state = "redeemed (recovery only)"
			}
			if time.Now().UnixMilli() >= i.ExpiresAt {
				state = "expired"
				if i.RedeemedAt > 0 && time.Now().Before(time.UnixMilli(i.RedeemedAt).Add(broker.RecoveryLifetime)) {
					state = "redeemed (recovery only)"
				}
			}
			fmt.Fprintln(out, i.ID, i.Name, time.UnixMilli(i.ExpiresAt).UTC().Format(time.RFC3339), state)
		}
		return 0
	case "invitations revoke":
		if !protocol.Route(*id) {
			return fail(protocol.ErrInvalid)
		}
		if err := broker.RevokeInvitation(c, *id); err != nil {
			return fail(err)
		}
		fmt.Fprintln(out, "Invitation and recovery canceled. An already issued registration is unchanged; use revoke --route to revoke it.")
		return 0
	case "register":
		id, e := broker.Register(c, *name, *bundle)
		if e != nil {
			return fail(e)
		}
		fmt.Fprintln(out, "Registered route:", id, "— credentials written only to the private bundle.")
		return 0
	case "revoke":
		if e = broker.Revoke(c, *route); e != nil {
			return fail(e)
		}
		fmt.Fprintln(out, "Registration revoked; active sessions close within about one second.")
		return 0
	case "serve":
		ctx, cancel := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
		defer cancel()
		b, e := broker.New(ctx, c)
		if e != nil {
			return fail(e)
		}
		defer b.Close()
		server := &http.Server{Addr: c.Listen, Handler: b, ReadHeaderTimeout: 5 * time.Second, ReadTimeout: 10 * time.Second, WriteTimeout: 15 * time.Second, IdleTimeout: 30 * time.Second, MaxHeaderBytes: 8192}
		ln, listenErr := net.Listen("tcp", c.Listen)
		if listenErr != nil {
			return fail(listenErr)
		}
		ln = broker.LimitListener(ln, c.MaxAgents+c.MaxSessions*2+16)
		defer ln.Close()
		done := make(chan error, 1)
		go func() {
			if c.Mode == "tls" {
				done <- server.ServeTLS(ln, c.Certificate, c.PrivateKey)
			} else {
				done <- server.Serve(ln)
			}
		}()
		fmt.Fprintln(out, "Deckline Relay protocol 1 listening on", c.Listen, "mode", c.Mode, "(no application plaintext or credentials logged)")
		select {
		case <-ctx.Done():
			b.Close()
			shutdown, end := context.WithTimeout(context.Background(), 5*time.Second)
			defer end()
			server.Shutdown(shutdown)
			return 0
		case e = <-done:
			if e != http.ErrServerClosed {
				return fail(e)
			}
			return 0
		}
	default:
		return 2
	}
}
