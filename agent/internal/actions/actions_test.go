package actions

import (
	"context"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func testStore(t *testing.T) Store {
	t.Helper()
	dir := t.TempDir()
	os.Chmod(dir, 0700)
	return Store{dir}
}
func definition(id string) Definition {
	return Definition{ID: id, Name: "Synthetic action", Type: "command", Enabled: true, TimeoutSeconds: 1, Executable: "/bin/true"}
}
func TestRegistryPersistenceValidationAndGrantIsolation(t *testing.T) {
	s := testStore(t)
	a := definition("first")
	if e := s.Put(a, false); e != nil {
		t.Fatal(e)
	}
	if s.Put(a, false) == nil {
		t.Fatal("duplicate ID")
	}
	if e := s.Grant("client", "first", true); e != nil {
		t.Fatal(e)
	}
	a.Name = "Renamed"
	if e := s.Put(a, true); e != nil || !s.Allowed("client", "first") {
		t.Fatal("metadata edit changed grant", e)
	}
	a.Arguments = []string{"literal; $(not-a-shell)"}
	if e := s.Put(a, true); e != nil || s.Allowed("client", "first") {
		t.Fatal("definition edit retained old authorization", e)
	}
	if e := s.Grant("client", "first", true); e != nil {
		t.Fatal(e)
	}
	if e := s.Put(definition("new-sensitive"), false); e != nil {
		t.Fatal(e)
	}
	if s.Allowed("client", "new-sensitive") || s.Allowed("other", "first") {
		t.Fatal("implicit permissions")
	}
	if e := s.Grant("client", "first", false); e != nil || s.Allowed("client", "first") {
		t.Fatal(e)
	}
	s.Grant("client", "first", true)
	if e := s.Remove("first"); e != nil || s.Allowed("client", "first") {
		t.Fatal("deletion left grant", e)
	}
	if s.Remove("missing") == nil || s.Grant("client", "missing", true) == nil || s.Put(definition("missing"), true) == nil {
		t.Fatal("unknown mutation")
	}
	r, e := (Store{s.Dir}).Read()
	if e != nil || len(r.Actions) != 1 || r.Version != 1 {
		t.Fatal("persistence", e)
	}
	st, _ := os.Stat(filepath.Join(s.Dir, "actions.json"))
	if st.Mode().Perm() != 0600 {
		t.Fatal("permissions")
	}
	before, _ := os.ReadFile(filepath.Join(s.Dir, "actions.json"))
	invalid := definition("bad")
	invalid.Name = "\n"
	if s.Put(invalid, false) == nil {
		t.Fatal("invalid accepted")
	}
	after, _ := os.ReadFile(filepath.Join(s.Dir, "actions.json"))
	if string(before) != string(after) {
		t.Fatal("failed mutation changed registry")
	}
}
func TestInvalidDefinitionsFailClosed(t *testing.T) {
	base := definition("valid")
	mutations := []func(*Definition){func(d *Definition) { d.ID = "../escape" }, func(d *Definition) { d.Name = "" }, func(d *Definition) { d.Description = strings.Repeat("a", 257) }, func(d *Definition) { d.TimeoutSeconds = 61 }, func(d *Definition) { d.Executable = "relative" }, func(d *Definition) { d.Executable = "/usr/bin/sudo" }, func(d *Definition) { d.Arguments = []string{"\x00"} }, func(d *Definition) { d.Arguments = make([]string, 33) }, func(d *Definition) { d.Type = "shell" }, func(d *Definition) { d.URL = "https://example.test/" }}
	for i, change := range mutations {
		d := base
		change(&d)
		if d.Validate() == nil {
			t.Fatalf("invalid %d", i)
		}
	}
	for _, u := range []string{"javascript:alert(1)", "file:///tmp/a", "https://user:pass@example.test/", "https://", "https://example.test/\n"} {
		d := Definition{ID: "url", Name: "URL", Type: "url", URL: u, TimeoutSeconds: 3}
		if d.Validate() == nil {
			t.Fatal("unsafe URL accepted")
		}
	}
	for _, d := range []Definition{{ID: "url", Name: "URL", Type: "url", URL: "https://example.test/path?q=x", TimeoutSeconds: 3}, {ID: "app", Name: "App", Type: "application", DesktopID: "org.test.App.desktop", TimeoutSeconds: 3}, {ID: "key", Name: "Key", Type: "shortcut", Shortcut: "ctrl+alt+t", TimeoutSeconds: 3}, {ID: "power", Name: "Power", Type: "system", System: "suspend", Confirmation: true, TimeoutSeconds: 3}, {ID: "lock", Name: "Lock", Type: "system", System: "lock", TimeoutSeconds: 3}} {
		if e := d.Validate(); e != nil {
			t.Fatal(d.Type, e)
		}
	}
	for _, d := range []Definition{{ID: "a", Name: "A", Type: "application", DesktopID: "../a.desktop", TimeoutSeconds: 1}, {ID: "k", Name: "K", Type: "shortcut", Shortcut: "ctrl;bad", TimeoutSeconds: 1}, {ID: "s", Name: "S", Type: "system", System: "shutdown", TimeoutSeconds: 1}, {ID: "s", Name: "S", Type: "system", System: "unknown", TimeoutSeconds: 1}} {
		if d.Validate() == nil {
			t.Fatal("invalid backend config")
		}
	}
}
func TestPrivateRegistryCorruptionAndConcurrentUpdates(t *testing.T) {
	for _, raw := range []string{`{"version":2,"actions":[],"grants":{}}`, `{"actions":[],"grants":{}}`, `{"version":1,"actions":[],"grants":null}`, `{"version":1,"version":1,"actions":[],"grants":{}}`, `{"version":1,"actions":[],"grants":{"c":["missing"]}}`} {
		s := testStore(t)
		os.WriteFile(filepath.Join(s.Dir, "actions.json"), []byte(raw), 0600)
		if _, e := s.Read(); e == nil {
			t.Fatal("corrupt registry accepted")
		}
	}
	s := testStore(t)
	var wg sync.WaitGroup
	for i := 0; i < 20; i++ {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			if e := s.Put(definition(fmt.Sprintf("id%d", i)), false); e != nil {
				t.Error(e)
			}
		}(i)
	}
	wg.Wait()
	r, e := s.Read()
	if e != nil || len(r.Actions) != 20 {
		t.Fatal("lost atomic update", e)
	}
	os.Chmod(filepath.Join(s.Dir, "actions.json"), 0644)
	if _, e = s.Read(); e == nil {
		t.Fatal("public registry accepted")
	}
	os.Remove(filepath.Join(s.Dir, "actions.json"))
	target := filepath.Join(t.TempDir(), "target")
	os.WriteFile(target, []byte(`{}`), 0600)
	os.Symlink(target, filepath.Join(s.Dir, "actions.json"))
	if _, e = s.Read(); e == nil {
		t.Fatal("symlink followed")
	}
}

type fakeBackend struct {
	available string
	calls     atomic.Int32
	hold      bool
	fail      bool
}

func (f *fakeBackend) Availability(context.Context, Definition) string {
	if f.available != "" {
		return f.available
	}
	return "available"
}
func (f *fakeBackend) Run(ctx context.Context, d Definition) (string, error) {
	f.calls.Add(1)
	if f.hold {
		<-ctx.Done()
		return "failed", ctx.Err()
	}
	if f.fail {
		return "failed", errors.New("synthetic secret must never be returned")
	}
	if d.Type != "command" {
		return "launched", nil
	}
	return "completed", nil
}
func manager(t *testing.T, backend Backend) (*Manager, Store) {
	t.Helper()
	s := testStore(t)
	m, e := New(context.Background(), s, backend, func(string) bool { return true })
	if e != nil {
		t.Fatal(e)
	}
	t.Cleanup(m.Close)
	return m, s
}
func req(n int) string { return fmt.Sprintf("00000000-0000-0000-0000-%012d", n) }
func waitResult(t *testing.T, m *Manager, client, id, state string) Execution {
	t.Helper()
	end := time.Now().Add(3 * time.Second)
	for {
		v, e := m.Status(client, id)
		if e == nil && v.State == state {
			return v
		}
		if time.Now().After(end) {
			t.Fatalf("expected %s, got %+v / %v", state, v, e)
		}
		time.Sleep(5 * time.Millisecond)
	}
}
func TestExecutionAuthorizationIdempotencyAndRestart(t *testing.T) {
	b := &fakeBackend{}
	m, s := manager(t, b)
	a := definition("one")
	s.Put(a, false)
	s.Put(definition("two"), false)
	if _, e := m.Execute("client", "one", req(1), ""); e == nil {
		t.Fatal("telemetry-only client executed")
	}
	if _, e := m.Discover("client"); e == nil {
		t.Fatal("unauthorized discovery")
	}
	s.Grant("client", "one", true)
	list, e := m.Discover("client")
	if e != nil || len(list) != 1 || list[0].ID != "one" {
		t.Fatal("per-action disclosure", e)
	}
	v, e := m.Execute("client", "one", req(1), "")
	if e != nil {
		t.Fatal(e)
	}
	waitResult(t, m, "client", v.ID, "completed")
	duplicate, e := m.Execute("client", "one", req(1), "")
	if e != nil || duplicate.ID != v.ID || b.calls.Load() != 1 {
		t.Fatal("duplicate execution", e)
	}
	s.Grant("client", "two", true)
	if _, e := m.Execute("client", "two", req(1), ""); e != Fault("request_conflict") {
		t.Fatal(e)
	}
	if _, e := m.Status("other", v.ID); e != Fault("action_unauthorized") {
		t.Fatal("cross-client result")
	}
	if _, e := m.Execute("client", "one", "not-uuid", ""); e != Fault("invalid_request") {
		t.Fatal(e)
	}
	recovered, e := New(context.Background(), s, b, func(string) bool { return true })
	if e != nil {
		t.Fatal(e)
	}
	defer recovered.Close()
	again, e := recovered.Execute("client", "one", req(1), "")
	if e != nil || again.ID != v.ID || b.calls.Load() != 1 {
		t.Fatal("restart replay", e)
	}
	s.Grant("client", "one", false)
	if _, e = m.Execute("client", "one", req(1), ""); e != Fault("action_unauthorized") {
		t.Fatal("revocation duplicate bypass")
	}
	s.Grant("client", "one", true)
	a.Enabled = false
	s.Put(a, true)
	if _, e = m.Execute("client", "one", req(2), ""); e != Fault("action_disabled") {
		t.Fatal(e)
	}
	a.Enabled = true
	s.Put(a, true)
	b.available = "unavailable"
	if _, e = m.Execute("client", "one", req(2), ""); e != Fault("action_unavailable") {
		t.Fatal(e)
	}
}
func TestConfirmationBindingExpiryAndReplay(t *testing.T) {
	m, s := manager(t, &fakeBackend{})
	d := definition("sensitive")
	d.Confirmation = true
	s.Put(d, false)
	s.Grant("c", d.ID, true)
	s.Grant("other", d.ID, true)
	var clock atomic.Int64
	clock.Store(time.Now().UnixMilli())
	m.Now = func() time.Time { return time.UnixMilli(clock.Load()) }
	if _, e := m.Execute("c", d.ID, req(1), ""); e != Fault("confirmation_required") {
		t.Fatal(e)
	}
	token, e := m.Confirm("c", d.ID, req(1))
	if e != nil {
		t.Fatal(e)
	}
	if _, e = m.Execute("other", d.ID, req(1), token.Token); e != Fault("confirmation_required") {
		t.Fatal("client binding")
	}
	if _, e = m.Execute("c", d.ID, req(2), token.Token); e != Fault("confirmation_required") {
		t.Fatal("request binding")
	}
	clock.Add(31000)
	if _, e = m.Execute("c", d.ID, req(1), token.Token); e != Fault("confirmation_required") {
		t.Fatal("expiry")
	}
	token, e = m.Confirm("c", d.ID, req(1))
	if e != nil {
		t.Fatal(e)
	}
	v, e := m.Execute("c", d.ID, req(1), token.Token)
	if e != nil {
		t.Fatal(e)
	}
	waitResult(t, m, "c", v.ID, "completed")
	dup, e := m.Execute("c", d.ID, req(1), token.Token)
	if e != nil || dup.ID != v.ID {
		t.Fatal("idempotent confirmed retry")
	}
	if _, e = m.Execute("c", d.ID, req(3), token.Token); e != Fault("confirmation_required") {
		t.Fatal("consumed challenge replay")
	}
}
func TestConcurrencyTimeoutRevocationAndUnknownRecovery(t *testing.T) {
	b := &fakeBackend{hold: true}
	m, s := manager(t, b)
	a := definition("slow")
	s.Put(a, false)
	for i := 0; i < 5; i++ {
		s.Grant(fmt.Sprint(i), a.ID, true)
	}
	first, e := m.Execute("0", a.ID, req(1), "")
	if e != nil {
		t.Fatal(e)
	}
	if _, e = m.Execute("0", a.ID, req(2), ""); e != Fault("action_busy") {
		t.Fatal("per-client concurrency")
	}
	for i := 1; i < 4; i++ {
		if _, e = m.Execute(fmt.Sprint(i), a.ID, req(i+2), ""); e != nil {
			t.Fatal(e)
		}
	}
	if _, e = m.Execute("4", a.ID, req(9), ""); e != Fault("action_busy") {
		t.Fatal("global concurrency")
	}
	s.Grant("0", a.ID, false)
	time.Sleep(350 * time.Millisecond)
	s.Grant("0", a.ID, true)
	waitResult(t, m, "0", first.ID, "canceled")
	waitResult(t, m, "1", findRequest(t, m, "1", req(3)), "timed_out")
	// A durable running record is unknown after a crash; it is not launched again.
	s2 := testStore(t)
	s2.Put(a, false)
	s2.Grant("c", a.ID, true)
	v := Execution{"execution", req(99), a.ID, "running", "", time.Now().UnixMilli(), time.Now().UnixMilli(), "c"}
	s2.locked(func() error { return s2.write("executions.json", journal{1, []savedExecution{{v, "c"}}}) })
	restarted, e := New(context.Background(), s2, &fakeBackend{}, func(string) bool { return true })
	if e != nil {
		t.Fatal(e)
	}
	defer restarted.Close()
	old, e := restarted.Execute("c", a.ID, req(99), "")
	if e != nil || old.State != "unknown" {
		t.Fatal("restart ambiguity", e)
	}
}
func findRequest(t *testing.T, m *Manager, client, request string) string {
	t.Helper()
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.entries[key(client, request)].ID
}
func TestRateLimitsAndBoundedHistory(t *testing.T) {
	m, s := manager(t, &fakeBackend{})
	d := definition("a")
	s.Put(d, false)
	s.Grant("c", "a", true)
	for i := 0; i < 10; i++ {
		v, e := m.Execute("c", "a", req(i), "")
		if e != nil {
			t.Fatal(e)
		}
		waitResult(t, m, "c", v.ID, "completed")
	}
	if _, e := m.Execute("c", "a", req(20), ""); e != Fault("action_limited") {
		t.Fatal("rate budget", e)
	}
	m.mu.Lock()
	for i := 0; i < 256; i++ {
		m.entries[fmt.Sprint(i)] = Execution{ID: fmt.Sprint(i), Client: "c", State: "completed", CreatedAt: time.Now().UnixMilli()}
	}
	m.mu.Unlock()
	if _, e := m.Execute("c", "a", req(21), ""); e != Fault("action_busy") {
		t.Fatal("bounded history", e)
	}
}

func TestExecutionJournalRejectsUnexpectedPublicFields(t *testing.T) {
	for _, code := range []string{"unexpected-local-content", ""} {
		t.Run(code, func(t *testing.T) {
			s := testStore(t)
			now := time.Now().UnixMilli()
			v := Execution{ID: "execution", RequestID: req(1), ActionID: "fixture", State: "completed", Code: code, CreatedAt: now, UpdatedAt: now, Client: "client"}
			if code == "" {
				v.UpdatedAt = now - 1
			}
			if err := s.locked(func() error { return s.write("executions.json", journal{1, []savedExecution{{v, "client"}}}) }); err != nil {
				t.Fatal(err)
			}
			if _, err := New(context.Background(), s, &fakeBackend{}, func(string) bool { return true }); err == nil {
				t.Fatal("malformed journal accepted")
			}
		})
	}
}
