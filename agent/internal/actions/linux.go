package actions

import (
	"bufio"
	"context"
	"errors"
	"io"
	"io/fs"
	"os"
	"os/exec"
	"path/filepath"
	"sort"
	"strings"
	"syscall"
	"time"
)

type Application struct {
	ID   string `json:"id"`
	Name string `json:"name"`
	Path string `json:"-"`
}

// Desktop entries are interpreted by GIO, not a home-grown Exec/shell parser.
func Applications() []Application {
	home, _ := os.UserHomeDir()
	data := os.Getenv("XDG_DATA_HOME")
	if data == "" {
		data = filepath.Join(home, ".local/share")
	}
	dirs := os.Getenv("XDG_DATA_DIRS")
	if dirs == "" {
		dirs = "/usr/local/share:/usr/share"
	}
	roots := append([]string{data}, strings.Split(dirs, ":")...)
	roots = append(roots, filepath.Join(home, ".local/share/flatpak/exports/share"), "/var/lib/flatpak/exports/share")
	return Discover(roots, strings.Split(os.Getenv("XDG_CURRENT_DESKTOP"), ":"))
}
func Discover(roots, desktops []string) []Application {
	out := []Application{}
	seen := map[string]bool{}
	visited := 0
	for _, root := range roots {
		if !filepath.IsAbs(root) {
			continue
		}
		base := filepath.Join(root, "applications")
		_ = filepath.WalkDir(base, func(path string, entry fs.DirEntry, err error) error {
			visited++
			if visited > 4096 {
				return fs.SkipAll
			}
			if err != nil {
				return nil
			}
			if entry.IsDir() {
				return nil
			}
			if !strings.HasSuffix(path, ".desktop") {
				return nil
			}
			relative, _ := filepath.Rel(base, path)
			id := strings.ReplaceAll(relative, string(filepath.Separator), "-")
			if seen[id] {
				return nil
			}
			seen[id] = true
			st, e := os.Stat(path)
			if e != nil || !st.Mode().IsRegular() || st.Size() > 32768 {
				return nil
			}
			f, e := os.Open(path)
			if e != nil {
				return nil
			}
			defer f.Close()
			values := map[string]string{}
			section := ""
			scanner := bufio.NewScanner(io.LimitReader(f, 32769))
			for scanner.Scan() {
				line := strings.TrimSpace(scanner.Text())
				if strings.HasPrefix(line, "[") {
					section = line
					continue
				}
				if section != "[Desktop Entry]" || strings.HasPrefix(line, "#") {
					continue
				}
				k, v, ok := strings.Cut(line, "=")
				if ok {
					values[strings.TrimSpace(k)] = strings.TrimSpace(v)
				}
			}
			if scanner.Err() != nil || values["Type"] != "Application" || values["Hidden"] == "true" || values["NoDisplay"] == "true" || !Text(values["Name"], 64, false) {
				return nil
			}
			matches := func(v string) bool {
				for _, d := range desktops {
					for _, item := range strings.Split(v, ";") {
						if d != "" && item == d {
							return true
						}
					}
				}
				return false
			}
			if values["OnlyShowIn"] != "" && !matches(values["OnlyShowIn"]) || matches(values["NotShowIn"]) {
				return nil
			}
			if values["TryExec"] != "" {
				if _, e := exec.LookPath(values["TryExec"]); e != nil {
					return nil
				}
			}
			if values["Exec"] == "" && values["DBusActivatable"] != "true" {
				return nil
			}
			if len(out) < 512 {
				out = append(out, Application{id, values["Name"], path})
			}
			return nil
		})
	}
	sort.Slice(out, func(i, j int) bool { return out[i].Name < out[j].Name })
	return out
}

type Backend interface {
	Availability(context.Context, Definition) string
	Run(context.Context, Definition) (string, error)
}
type Linux struct{}

func executable(path string) bool {
	st, e := os.Stat(path)
	return e == nil && st.Mode().IsRegular() && st.Mode().Perm()&0111 != 0
}
func graphical() bool       { return os.Getenv("WAYLAND_DISPLAY") != "" || os.Getenv("DISPLAY") != "" }
func tool(name string) bool { _, e := exec.LookPath(name); return e == nil }
func (Linux) Availability(ctx context.Context, d Definition) string {
	if os.Geteuid() == 0 {
		return "privileged_agent_unsupported"
	}
	if ctx.Err() != nil {
		return "backend_unavailable"
	}
	if d.Validate() != nil {
		return "invalid_configuration"
	}
	switch d.Type {
	case "command":
		if !executable(d.Executable) {
			return "executable_unavailable"
		}
	case "application":
		if !graphical() || !tool("gio") {
			return "graphical_session_unavailable"
		}
		for _, a := range Applications() {
			if a.ID == d.DesktopID {
				return "available"
			}
		}
		return "application_unavailable"
	case "url":
		if !graphical() || !tool("gio") {
			return "graphical_session_unavailable"
		}
	case "shortcut":
		if os.Getenv("XDG_SESSION_TYPE") != "x11" || !tool("xdotool") {
			return "shortcut_backend_unavailable"
		}
	case "system":
		if !tool("busctl") {
			return "session_backend_unavailable"
		}
		probe, stop := context.WithTimeout(ctx, time.Second)
		defer stop()
		if d.System == "lock" {
			b, e := boundedProbe(probe, "--user", "--no-pager", "introspect", "org.freedesktop.ScreenSaver", "/ScreenSaver", "org.freedesktop.ScreenSaver")
			if e != nil || len(b) > 16384 || !strings.Contains(string(b), ".Lock") {
				return "session_backend_unavailable"
			}
		}
		if d.System != "lock" {
			method := map[string]string{"suspend": "CanSuspend", "restart": "CanReboot", "shutdown": "CanPowerOff"}[d.System]
			b, e := boundedProbe(probe, "--system", "call", "org.freedesktop.login1", "/org/freedesktop/login1", "org.freedesktop.login1.Manager", method)
			if e != nil || strings.TrimSpace(string(b)) != `s "yes"` {
				return "system_authorization_unavailable"
			}
		}
	}
	return "available"
}
func (Linux) Run(ctx context.Context, d Definition) (string, error) {
	if (Linux{}).Availability(ctx, d) != "available" {
		return "failed", errors.New("backend unavailable")
	}
	var args []string
	program := ""
	state := "launched"
	switch d.Type {
	case "command":
		program = d.Executable
		args = d.Arguments
		state = "completed"
	case "application":
		program = "gio"
		for _, a := range Applications() {
			if a.ID == d.DesktopID {
				args = []string{"launch", a.Path}
				break
			}
		}
		if len(args) == 0 {
			return "failed", errors.New("application unavailable")
		}
	case "url":
		program = "gio"
		args = []string{"open", d.URL}
	case "shortcut":
		program = "xdotool"
		args = []string{"key", "--clearmodifiers", d.Shortcut}
	case "system":
		program = "busctl"
		if d.System == "lock" {
			args = []string{"--user", "call", "org.freedesktop.ScreenSaver", "/ScreenSaver", "org.freedesktop.ScreenSaver", "Lock"}
		} else {
			method := map[string]string{"suspend": "Suspend", "restart": "Reboot", "shutdown": "PowerOff"}[d.System]
			args = []string{"--system", "call", "org.freedesktop.login1", "/org/freedesktop/login1", "org.freedesktop.login1.Manager", method, "b", "false"}
		}
	}
	cmd := exec.CommandContext(ctx, program, args...)
	// Managed scripts are bounded process groups; desktop/session launchers can hand
	// off to desktop activation. Neither stdout nor stderr is captured or returned.
	output, e := os.OpenFile(os.DevNull, os.O_WRONLY, 0)
	if e != nil {
		return "failed", e
	}
	defer output.Close()
	cmd.Stdout = output
	cmd.Stderr = output
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	cmd.WaitDelay = 300 * time.Millisecond
	cmd.Cancel = func() error {
		if cmd.Process == nil {
			return os.ErrProcessDone
		}
		return syscall.Kill(-cmd.Process.Pid, syscall.SIGKILL)
	}
	e = cmd.Run()
	if d.Type == "command" && cmd.Process != nil {
		_ = syscall.Kill(-cmd.Process.Pid, syscall.SIGKILL)
	}
	if e != nil {
		return "failed", errors.New("action execution failed")
	}
	return state, nil
}

type limitedOutput struct{ data []byte }

func (b *limitedOutput) Write(p []byte) (int, error) {
	if len(b.data)+len(p) > 16384 {
		return 0, errors.New("probe output limit")
	}
	b.data = append(b.data, p...)
	return len(p), nil
}
func boundedProbe(ctx context.Context, args ...string) ([]byte, error) {
	cmd := exec.CommandContext(ctx, "busctl", args...)
	var out limitedOutput
	cmd.Stdout = &out
	cmd.Stderr = io.Discard
	cmd.WaitDelay = 100 * time.Millisecond
	e := cmd.Run()
	return out.data, e
}
