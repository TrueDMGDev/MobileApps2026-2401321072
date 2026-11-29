package telemetry

import (
	"context"
	"errors"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"time"
)

type Linux struct {
	Root              string // Empty on the real host; fixtures supply a temporary proc/sys root.
	Interface         string
	previousCPU       *CPUCounters
	previousNetwork   *NetworkCounters
	previousInterface string
	previousTime      time.Time
}

func (l *Linux) path(path string) string {
	if l.Root != "" && strings.HasPrefix(path, l.Root+string(os.PathSeparator)) {
		return path
	}
	return filepath.Join(l.Root, path)
}
func (l *Linux) read(path string) string {
	f, e := os.Open(l.path(path))
	if e != nil {
		return ""
	}
	defer f.Close()
	b, e := io.ReadAll(io.LimitReader(f, 2*1024*1024+1))
	if e != nil || len(b) > 2*1024*1024 {
		return ""
	}
	return strings.TrimSpace(string(b))
}
func (l *Linux) glob(pattern string) []string {
	paths, _ := filepath.Glob(l.path(pattern))
	sort.Strings(paths)
	if len(paths) > 64 {
		paths = paths[:64]
	}
	return paths
}
func (l *Linux) CPUModel() string {
	for _, line := range strings.Split(l.read("/proc/cpuinfo"), "\n") {
		k, v, ok := strings.Cut(line, ":")
		if ok && strings.TrimSpace(k) == "model name" {
			return strings.TrimSpace(v)
		}
	}
	return "Unknown CPU"
}
func (l *Linux) cpuTemperature() (*float64, string) {
	// AMD Tdie is preferred, then the explicitly labelled control temperature; Intel package fallback.
	for _, label := range []string{"Tdie", "Tctl", "Package id 0"} {
		for _, dir := range l.glob("/sys/class/hwmon/hwmon*") {
			name := l.read(dir + "/name")
			if name != "k10temp" && name != "coretemp" {
				continue
			}
			for _, p := range l.glob(dir + "/temp*_label") {
				if l.read(p) == label {
					v := Number(l.read(strings.TrimSuffix(p, "_label")+"_input"), -50000, 200000)
					if v != nil {
						c := *v / 1000
						return &c, name + ":" + label
					}
				}
			}
		}
	}
	return nil, ""
}
func (l *Linux) defaultInterface() string {
	if l.Interface != "" {
		if l.Interface == "lo" || strings.ContainsAny(l.Interface, "/\\\x00") {
			return ""
		}
		return l.Interface
	}
	best := ""
	metric := int64(1 << 62)
	for _, line := range strings.Split(l.read("/proc/net/route"), "\n") {
		f := strings.Fields(line)
		if len(f) < 8 || f[1] != "00000000" || f[0] == "lo" {
			continue
		}
		flags, e := strconv.ParseUint(f[3], 16, 32)
		m, e2 := strconv.ParseInt(f[6], 10, 64)
		if e != nil || e2 != nil || flags&1 == 0 || m < 0 || m >= metric {
			continue
		}
		if _, e = os.Stat(filepath.Join(l.Root, "/sys/class/net", f[0], "device")); e != nil {
			continue
		}
		best, metric = f[0], m
	}
	return best
}
func (l *Linux) amdGPUs() []GPU {
	result := []GPU{}
	for _, card := range l.glob("/sys/class/drm/card[0-9]*") {
		if strings.Contains(filepath.Base(card), "-") {
			continue
		}
		dev := card + "/device"
		if l.read(dev+"/vendor") != "0x1002" {
			continue
		}
		real, e := filepath.EvalSymlinks(dev)
		if e != nil {
			continue
		}
		pci := filepath.Base(real)
		if len(pci) != 12 {
			continue
		}
		id := l.read(dev + "/device")
		name := l.read(dev + "/product_name")
		if name == "" {
			name = "AMD GPU (PCI 1002:" + strings.TrimPrefix(id, "0x") + ")"
		}
		g := GPU{ID: "pci-" + pci, Name: name, UsagePercent: Number(l.read(dev+"/gpu_busy_percent"), 0, 100)}
		for _, h := range l.glob(dev + "/hwmon/hwmon*") {
			if l.read(h+"/name") != "amdgpu" {
				continue
			}
			for _, p := range l.glob(h + "/temp*_label") {
				label := l.read(p)
				if label != "edge" && label != "junction" {
					continue
				}
				v := Number(l.read(strings.TrimSuffix(p, "_label")+"_input"), -50000, 200000)
				if v == nil {
					continue
				}
				c := *v / 1000
				if label == "edge" {
					g.TemperatureC = &c
				} else {
					g.HotspotTemperatureC = &c
				}
			}
		}
		if u, e := strconv.ParseUint(l.read(dev+"/mem_info_vram_used"), 10, 64); e == nil {
			g.VRAMUsedBytes = &u
		}
		if t, e := strconv.ParseUint(l.read(dev+"/mem_info_vram_total"), 10, 64); e == nil && t > 0 {
			g.VRAMTotalBytes = &t
		}
		if g.VRAMUsedBytes != nil && g.VRAMTotalBytes != nil {
			g.VRAMUsagePercent = Percent(*g.VRAMUsedBytes, *g.VRAMTotalBytes)
		}
		result = append(result, g)
	}
	return result
}

// Bounded output and context timeout keep an optional external provider from stalling collection.
type boundedOutput struct{ b []byte }

func (b *boundedOutput) Write(p []byte) (int, error) {
	if len(b.b)+len(p) > 16384 {
		return 0, errors.New("provider output too large")
	}
	b.b = append(b.b, p...)
	return len(p), nil
}
func nvidia(ctx context.Context) []GPU {
	path, e := exec.LookPath("nvidia-smi")
	if e != nil {
		return nil
	}
	ctx, cancel := context.WithTimeout(ctx, 700*time.Millisecond)
	defer cancel()
	cmd := exec.CommandContext(ctx, path, "--query-gpu=pci.bus_id,name,utilization.gpu,temperature.gpu,memory.used,memory.total", "--format=csv,noheader,nounits")
	cmd.WaitDelay = 100 * time.Millisecond
	out := &boundedOutput{}
	cmd.Stdout = out
	cmd.Stderr = io.Discard
	if cmd.Run() != nil {
		return nil
	}
	return ParseNVIDIA(string(out.b))
}
func (l *Linux) Sample(ctx context.Context, now time.Time) Snapshot {
	s := Snapshot{Type: "telemetry", APIVersion: 1, Timestamp: now.UTC(), GPUs: l.amdGPUs()}
	if l.Root == "" {
		s.GPUs = append(s.GPUs, nvidia(ctx)...)
	}
	if len(s.GPUs) > 16 {
		s.GPUs = s.GPUs[:16]
	}
	if c, e := ParseCPU(l.read("/proc/stat")); e == nil {
		if l.previousCPU != nil {
			s.CPUUsagePercent = CPUUsage(*l.previousCPU, c)
		}
		l.previousCPU = &c
	} else {
		l.previousCPU = nil
	}
	s.CPUTemperatureC, s.CPUTemperatureSensor = l.cpuTemperature()
	s.MemoryTotalBytes, s.MemoryAvailableBytes, s.MemoryUsedBytes, s.MemoryUsagePercent = ParseMemory(l.read("/proc/meminfo"))
	name := l.defaultInterface()
	s.NetworkInterface = name
	if c, ok := ParseNetwork(l.read("/proc/net/dev"), name); ok && name != "" {
		if l.previousNetwork != nil && l.previousInterface == name {
			s.NetworkDownloadBytesPerSecond, s.NetworkUploadBytesPerSecond = NetworkRates(*l.previousNetwork, c, now.Sub(l.previousTime))
		}
		l.previousNetwork = &c
	} else {
		l.previousNetwork = nil
	}
	l.previousInterface = name
	l.previousTime = now
	sort.Slice(s.GPUs, func(i, j int) bool { return s.GPUs[i].ID < s.GPUs[j].ID })
	return s
}
