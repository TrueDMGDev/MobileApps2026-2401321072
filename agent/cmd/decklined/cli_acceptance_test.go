package main

import (
	"bytes"
	"encoding/pem"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/agent/internal/provision"
	"github.com/TrueDMGDev/MobileApps2026-2401321072/relay/broker"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"syscall"
	"testing"
	"time"
)

// Opt-in real subprocess acceptance: normal Go TLS with a process-scoped test
// root, operator CLI invitation, agent stdin redemption and two running agents.
// All state/listeners are temporary and loopback-only. No registration file moves.
func TestControlledCLIInvitationAcceptance(t *testing.T) {
	if os.Getenv("DECKLINE_CLI_ACCEPTANCE") != "1" {
		t.Skip("opt-in loopback CLI acceptance")
	}
	r := newOnboardingRelay(t, false)
	dir := t.TempDir()
	os.Chmod(dir, 0700)
	wd, _ := os.Getwd()
	agentRoot := filepath.Clean(filepath.Join(wd, "../.."))
	relayRoot := filepath.Join(agentRoot, "../relay")
	goTool, err := exec.LookPath("go")
	if err != nil {
		t.Fatal(err)
	}
	agentBinary := filepath.Join(dir, "decklined")
	relayBinary := filepath.Join(dir, "deckline-relay")
	for _, item := range [][3]string{{agentRoot, agentBinary, "./cmd/decklined"}, {relayRoot, relayBinary, "./cmd/deckline-relay"}} {
		c := exec.Command(goTool, "build", "-o", item[1], item[2])
		c.Dir = item[0]
		if b, e := c.CombinedOutput(); e != nil {
			t.Fatalf("build: %v %s", e, b)
		}
	}
	configPath := filepath.Join(dir, "relay-config.json")
	// The fixture writes its configuration through the production validated API.
	if e := broker.WriteConfig(configPath, r.cfg); e != nil {
		t.Fatal(e)
	}
	ca := filepath.Join(dir, "test-ca.pem")
	if e := os.WriteFile(ca, pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: r.server.Certificate().Raw}), 0600); e != nil {
		t.Fatal(e)
	}
	var transcript bytes.Buffer
	command := func(binary, input string, args ...string) {
		t.Helper()
		c := exec.Command(binary, args...)
		c.Stdin = strings.NewReader(input)
		c.Env = append(os.Environ(), "SSL_CERT_FILE="+ca)
		b, e := c.CombinedOutput()
		transcript.Write(b)
		if e != nil {
			t.Fatalf("CLI operation %s failed: %v %s", args[0], e, b)
		}
	}
	var processes []*exec.Cmd
	t.Cleanup(func() {
		for _, c := range processes {
			if c.ProcessState == nil {
				c.Process.Signal(syscall.SIGTERM)
				c.Wait()
			}
		}
	})
	for index := range 2 {
		state := filepath.Join(dir, []string{"agent-a", "agent-b"}[index])
		invitePath := filepath.Join(dir, []string{"invite-a", "invite-b"}[index])
		command(relayBinary, "", "invite", "--config", configPath, "--name", []string{"Desktop A", "Desktop B"}[index], "--out", invitePath)
		invitation, e := os.ReadFile(invitePath)
		if e != nil {
			t.Fatal(e)
		}
		listener, e := net.Listen("tcp", "127.0.0.1:0")
		if e != nil {
			t.Fatal(e)
		}
		address := listener.Addr().String()
		listener.Close()
		command(agentBinary, "", "setup", "--non-interactive", "--state-dir", state, "--name", []string{"Desktop A", "Desktop B"}[index], "--listen", address)
		command(agentBinary, string(invitation), "relay", "connect", "--state-dir", state, "--invitation-file", "-", "--accept-relay", r.cfg.PublicURL)
		store := provision.Store{Dir: state}
		settings, _ := store.Load()
		before, _ := store.Fingerprint()
		command(agentBinary, "", "setup", "--non-interactive", "--state-dir", state)
		after, _ := store.Fingerprint()
		current, _ := store.Load()
		if before != after || settings.ID != current.ID {
			t.Fatal("repeat setup changed trust")
		}
		log, e := os.OpenFile(filepath.Join(dir, []string{"agent-a.log", "agent-b.log"}[index]), os.O_CREATE|os.O_EXCL|os.O_RDWR, 0600)
		if e != nil {
			t.Fatal(e)
		}
		defer log.Close()
		serve := exec.Command(agentBinary, "serve", "--state-dir", state)
		serve.Env = append(os.Environ(), "SSL_CERT_FILE="+ca)
		serve.Stdout = log
		serve.Stderr = log
		if e = serve.Start(); e != nil {
			t.Fatal(e)
		}
		processes = append(processes, serve)
		deadline := time.Now().Add(5 * time.Second)
		for r.broker.Stats().Agents < index+1 && time.Now().Before(deadline) {
			time.Sleep(20 * time.Millisecond)
		}
		if r.broker.Stats().Agents != index+1 {
			t.Fatal("live agent registration not established")
		}
		command(agentBinary, "", "doctor", "--state-dir", state)
		reg, _ := store.Relay()
		if strings.Contains(transcript.String(), reg.Registration.AgentToken) || strings.Contains(transcript.String(), reg.Registration.Admission) || bytes.Contains(transcript.Bytes(), invitation) {
			t.Fatal("secret in CLI transcript")
		}
		t.Logf("Agent %d: CLI setup, invitation via stdin, normal HTTPS redemption, identity preservation, outbound authenticated WSS and live doctor passed", index+1)
	}
	if r.broker.Stats().Agents != 2 {
		t.Fatal("two independent active agents not observed")
	}
	for _, c := range processes {
		c.Process.Signal(syscall.SIGTERM)
		if e := c.Wait(); e != nil {
			t.Fatal("graceful agent stop", e)
		}
	}
	deadline := time.Now().Add(5 * time.Second)
	for r.broker.Stats().Agents != 0 && time.Now().Before(deadline) {
		time.Sleep(20 * time.Millisecond)
	}
	if r.broker.Stats().Agents != 0 {
		t.Fatal("stopped agents retained outbound control")
	}
	state := filepath.Join(dir, "agent-a")
	store := provision.Store{Dir: state}
	beforeSettings, _ := store.Load()
	beforeFingerprint, _ := store.Fingerprint()
	beforeRelay, _ := store.Relay()
	boot := func() *exec.Cmd {
		c := exec.Command(agentBinary, "serve", "--state-dir", state)
		c.Env = append(os.Environ(), "SSL_CERT_FILE="+ca)
		if err := c.Start(); err != nil {
			t.Fatal(err)
		}
		processes = append(processes, c)
		return c
	}
	command(agentBinary, "", "relay", "disconnect", "--state-dir", state)
	disabled := boot()
	deadline = time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		if status, _ := liveRelayStatus(store); status == "disabled" {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	if status, _ := liveRelayStatus(store); status != "disabled" || r.broker.Stats().Agents != 0 {
		t.Fatal("disabled configuration opened outbound control")
	}
	command(agentBinary, "", "doctor", "--state-dir", state)
	disabled.Process.Signal(syscall.SIGTERM)
	if err := disabled.Wait(); err != nil {
		t.Fatal("disabled agent shutdown", err)
	}
	command(agentBinary, "", "relay", "reconnect", "--state-dir", state)
	reenabled := boot()
	deadline = time.Now().Add(5 * time.Second)
	for r.broker.Stats().Agents != 1 && time.Now().Before(deadline) {
		time.Sleep(20 * time.Millisecond)
	}
	if r.broker.Stats().Agents != 1 {
		t.Fatal("re-enabled registration did not recover outbound control")
	}
	command(agentBinary, "", "doctor", "--state-dir", state)
	reenabled.Process.Signal(syscall.SIGTERM)
	if err := reenabled.Wait(); err != nil {
		t.Fatal("re-enabled agent shutdown", err)
	}
	afterSettings, _ := store.Load()
	afterFingerprint, _ := store.Fingerprint()
	afterRelay, _ := store.Relay()
	if beforeSettings.ID != afterSettings.ID || beforeFingerprint != afterFingerprint || beforeRelay.Registration != afterRelay.Registration || afterRelay.Disabled {
		t.Fatal("disable/re-enable changed identity or registration")
	}
	t.Log("Disabled startup retained local HTTPS without outbound control; re-enable recovered the same registration and trust")
	t.Log("Two agents registered with the same relay; all listeners stopped; no SSH, SCP, JSON editing or registration-bundle transfer")
}
