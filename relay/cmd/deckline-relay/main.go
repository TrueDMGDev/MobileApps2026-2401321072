// deckline-relay is a regular-user opaque stream broker. Administration is local CLI only.
package main

import (
	"context"
	"flag"
	"fmt"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/broker"
	"io"
	"net"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"syscall"
	"time"
)

func main() { os.Exit(run(os.Args[1:], os.Stdout, os.Stderr)) }
func run(args []string, out, errOut io.Writer) int {
	if len(args) == 0 {
		fmt.Fprintln(out, "deckline-relay protocol 1\nCommands: init, register, revoke, serve. Administration is local only.")
		return 0
	}
	f := flag.NewFlagSet(args[0], flag.ContinueOnError)
	f.SetOutput(errOut)
	path := f.String("config", "", "private versioned JSON configuration")
	name := f.String("name", "", "operator registration label")
	bundle := f.String("out", "", "new private registration bundle file")
	route := f.String("route", "", "registration route to revoke")
	if f.Parse(args[1:]) != nil || f.NArg() != 0 || *path == "" {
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
	switch args[0] {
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
