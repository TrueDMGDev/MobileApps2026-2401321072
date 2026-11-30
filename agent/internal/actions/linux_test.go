package actions

import (
	"context"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func script(t *testing.T, path, body string) {
	t.Helper()
	if e := os.WriteFile(path, []byte("#!/bin/sh\n"+body), 0700); e != nil {
		t.Fatal(e)
	}
}
func TestDesktopDiscoveryVisibilityPrecedenceAndFlatpakIDs(t *testing.T) {
	high, low := t.TempDir(), t.TempDir()
	for _, d := range []string{high, low} {
		os.Mkdir(filepath.Join(d, "applications"), 0700)
	}
	write := func(root, id, body string) {
		os.WriteFile(filepath.Join(root, "applications", id), []byte("[Desktop Entry]\nType=Application\nName=Synthetic\nExec=/bin/true %U\n"+body), 0600)
	}
	write(high, "hidden.desktop", "Hidden=true\n")
	write(low, "hidden.desktop", "")
	write(high, "nodisplay.desktop", "NoDisplay=true\n")
	write(high, "wrong.desktop", "OnlyShowIn=GNOME;\n")
	write(high, "excluded.desktop", "NotShowIn=KDE;\n")
	write(high, "missing.desktop", "TryExec=deckline-impossible-binary\n")
	write(high, "org.fixture.Flatpak.desktop", "OnlyShowIn=KDE;\nX-Flatpak=org.fixture.Flatpak\n")
	write(low, "visible.desktop", "")
	apps := Discover([]string{high, low}, []string{"KDE"})
	if len(apps) != 2 {
		t.Fatalf("visibility/override: %+v", apps)
	}
	for _, a := range apps {
		if strings.Contains(a.ID, "hidden") {
			t.Fatal("lower entry bypassed tombstone")
		}
	}
}
func TestManagedCommandsHaveLiteralArgumentsBoundedOutputAndTimeoutCleanup(t *testing.T) {
	dir := t.TempDir()
	marker := filepath.Join(dir, "marker")
	exe := filepath.Join(dir, "fixture")
	script(t, exe, "printf '%s\\n' \"$2\" > \"$1\"\ni=0; while [ $i -lt 10000 ]; do printf 'discarded output'; printf 'discarded error' >&2; i=$((i+1)); done\n")
	d := definition("literal")
	d.Executable = exe
	d.Arguments = []string{marker, "$(touch /tmp/DECKLINE_MUST_NOT_EXIST); $HOME | >"}
	state, e := (Linux{}).Run(context.Background(), d)
	if e != nil || state != "completed" {
		t.Fatal(e)
	}
	content, _ := os.ReadFile(marker)
	if string(content) != d.Arguments[1]+"\n" {
		t.Fatal("argument interpretation")
	}
	childMarker := filepath.Join(dir, "child-must-not-complete")
	script(t, exe, "(sleep 0.3; printf escaped > '"+childMarker+"') &\nwait\n")
	ctx, cancel := context.WithTimeout(context.Background(), 100*time.Millisecond)
	defer cancel()
	start := time.Now()
	if _, e = (Linux{}).Run(ctx, d); e == nil || time.Since(start) > time.Second {
		t.Fatal("timeout or process group cleanup", e)
	}
	time.Sleep(350 * time.Millisecond)
	if _, err := os.Stat(childMarker); !os.IsNotExist(err) {
		t.Fatal("timed-out process group left a child running")
	}
	d.Executable = filepath.Join(dir, "missing")
	if (Linux{}).Availability(context.Background(), d) != "executable_unavailable" {
		t.Fatal("missing executable")
	}
}
func TestSessionBackendsUseOnlyMockToolsAndReportLaunchSemantics(t *testing.T) {
	shells := []string{"/bin/sh"}
	// Resolve before the fixture replaces PATH with mock tools only.
	for _, name := range []string{"bash", "dash"} {
		if path, err := exec.LookPath(name); err == nil {
			shells = append(shells, path)
		} else {
			t.Logf("%s is not installed; exercising the other available shells", name)
		}
	}
	for _, shell := range shells {
		t.Run(filepath.Base(shell), func(t *testing.T) {
			testSessionBackendsWithShell(t, shell)
		})
	}
}
func testSessionBackendsWithShell(t *testing.T, shell string) {
	t.Helper()
	dir := t.TempDir()
	t.Setenv("PATH", dir)
	t.Setenv("WAYLAND_DISPLAY", "fixture")
	t.Setenv("XDG_SESSION_TYPE", "wayland")
	t.Setenv("XDG_CURRENT_DESKTOP", "KDE")
	data := t.TempDir()
	t.Setenv("XDG_DATA_HOME", data)
	t.Setenv("XDG_DATA_DIRS", data)
	os.Mkdir(filepath.Join(data, "applications"), 0700)
	os.WriteFile(filepath.Join(data, "applications", "fixture.desktop"), []byte("[Desktop Entry]\nType=Application\nName=Fixture\nExec=literal-not-executed %U\n"), 0600)
	marker := filepath.Join(dir, "calls")
	for _, name := range []string{"gio", "busctl", "xdotool"} {
		body := "printf '%s\\n' \"$*\" >> '" + marker + "'\n" + `case "$*" in
*Can*) printf '%s\n' 's "yes"';;
*introspect*) printf '%s\n' '.Lock method';;
esac
`
		if err := os.WriteFile(filepath.Join(dir, name), []byte("#!"+shell+"\n"+body), 0700); err != nil {
			t.Fatal(err)
		}
	}
	// Verify exact bytes from the mock, without invoking the real system bus.
	response, err := exec.Command(filepath.Join(dir, "busctl"), "CanSuspend").Output()
	if err != nil || string(response) != "s \"yes\"\n" {
		t.Fatalf("mock authorization response: %q, error: %v", response, err)
	}
	for _, d := range []Definition{{ID: "app", Name: "App", Type: "application", DesktopID: "fixture.desktop", TimeoutSeconds: 1}, {ID: "url", Name: "URL", Type: "url", URL: "https://example.invalid/", TimeoutSeconds: 1}, {ID: "lock", Name: "Lock", Type: "system", System: "lock", TimeoutSeconds: 1}} {
		if availability := (Linux{}).Availability(context.Background(), d); availability != "available" {
			t.Fatal(availability)
		}
		state, e := (Linux{}).Run(context.Background(), d)
		if e != nil || state != "launched" {
			t.Fatal("request acceptance", e)
		}
	}
	key := Definition{ID: "key", Name: "Key", Type: "shortcut", Shortcut: "ctrl+alt+t", TimeoutSeconds: 1}
	if (Linux{}).Availability(context.Background(), key) != "shortcut_backend_unavailable" {
		t.Fatal("Wayland falsely supported")
	}
	t.Setenv("XDG_SESSION_TYPE", "x11")
	if state, e := (Linux{}).Run(context.Background(), key); e != nil || state != "launched" {
		t.Fatal(e)
	}
	// Power calls below invoke ONLY the temporary mock busctl executable.
	for _, system := range []string{"suspend", "restart", "shutdown"} {
		d := Definition{ID: system, Name: "Mock power", Type: "system", System: system, Confirmation: true, TimeoutSeconds: 1}
		state, e := (Linux{}).Run(context.Background(), d)
		if e != nil || state != "launched" {
			t.Fatal("mock system", system, e)
		}
	}
	content, _ := os.ReadFile(marker)
	if !strings.Contains(string(content), "b false") {
		t.Fatal("interactive authorization was not explicitly disabled")
	}
	t.Setenv("WAYLAND_DISPLAY", "")
	t.Setenv("DISPLAY", "")
	d := Definition{ID: "url", Name: "URL", Type: "url", URL: "https://example.invalid/", TimeoutSeconds: 1}
	if (Linux{}).Availability(context.Background(), d) != "graphical_session_unavailable" {
		t.Fatal("missing session")
	}
}
