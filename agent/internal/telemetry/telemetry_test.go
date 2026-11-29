package telemetry

import (
	"context"
	"math"
	"os"
	"path/filepath"
	"sync"
	"testing"
	"time"
)

func TestCPUAndMemory(t *testing.T) {
	c, e := ParseCPU("cpu 100 10 30 400 20 5 5 0 1000 1000\ncpu0 1")
	if e != nil || c.Total != 570 || c.Idle != 420 {
		t.Fatalf("counters: %+v %v", c, e)
	}
	v := CPUUsage(c, CPUCounters{670, 470})
	if v == nil || *v != 50 {
		t.Fatal("CPU delta")
	}
	for _, next := range []CPUCounters{c, {1, 1}, {600, 500}} {
		if CPUUsage(c, next) != nil {
			t.Fatal("reset or invalid delta")
		}
	}
	for _, bad := range []string{"cpu 1", "cpu -1 0 0 0 0 0 0 0", "cpu 18446744073709551615 1 0 0 0 0 0 0"} {
		if _, err := ParseCPU(bad); err == nil {
			t.Fatal("accepted malformed counters")
		}
	}
	total, available, used, p := ParseMemory("MemTotal: 100 kB\nMemAvailable: 25 kB")
	if *total != 102400 || *available != 25600 || *used != 76800 || *p != 75 {
		t.Fatal("memory units")
	}
	for _, bad := range []string{"MemTotal: 0 kB", "MemTotal: -1 kB", "MemTotal: 100 kB\nMemAvailable: 101 kB", "MemTotal: 100 kB"} {
		_, _, u, p := ParseMemory(bad)
		if u != nil || p != nil {
			t.Fatal("fabricated memory")
		}
	}
	if Percent(0, 1) == nil || *Percent(0, 1) != 0 || Percent(2, 1) != nil {
		t.Fatal("valid zero vs missing")
	}
}
func TestNetworkAndNVIDIA(t *testing.T) {
	c, ok := ParseNetwork("eth0: 100 0 0 0 0 0 0 0 200 0 0 0 0 0 0 0", "eth0")
	if !ok || c.RX != 100 || c.TX != 200 {
		t.Fatal(c)
	}
	rx, tx := NetworkRates(c, NetworkCounters{200, 400}, 2*time.Second)
	if *rx != 50 || *tx != 100 {
		t.Fatal("rate")
	}
	rx, tx = NetworkRates(c, NetworkCounters{0, 400}, time.Second)
	if rx != nil || *tx != 200 {
		t.Fatal("reset")
	}
	for _, d := range []time.Duration{0, -1, 11 * time.Second} {
		r, x := NetworkRates(c, c, d)
		if r != nil || x != nil {
			t.Fatal("bad interval")
		}
	}
	if _, ok := ParseNetwork("eth0: broken", "eth0"); ok {
		t.Fatal("bad network")
	}
	g := ParseNVIDIA("00000000:03:00.0, Example GPU, 0, 45, 256, 1024\n00000000:04:00.0, Other, N/A, N/A, N/A, N/A")
	if len(g) != 2 || g[0].ID != "pci-0000:03:00.0" || *g[0].VRAMUsagePercent != 25 || *g[0].VRAMUsedBytes != 256*1048576 || g[1].UsagePercent != nil {
		t.Fatal(g)
	}
	for _, s := range []string{"NaN", "Inf", "-1", "101"} {
		if Number(s, 0, 100) != nil {
			t.Fatal("bad number")
		}
	}
}
func fixture(t *testing.T, root, path, text string) {
	t.Helper()
	p := filepath.Join(root, path)
	if err := os.MkdirAll(filepath.Dir(p), 0700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(p, []byte(text), 0600); err != nil {
		t.Fatal(err)
	}
}
func TestLinuxDiscoveryAndMissingSensors(t *testing.T) {
	root := t.TempDir()
	l := Linux{Root: root, Interface: "eth0"}
	now := time.Now()
	empty := l.Sample(context.Background(), now)
	if empty.CPUUsagePercent != nil || empty.CPUTemperatureC != nil || empty.MemoryUsedBytes != nil || len(empty.GPUs) != 0 {
		t.Fatal("unsupported hardware")
	}
	fixture(t, root, "proc/stat", "cpu 0 0 0 100 0 0 0 0")
	fixture(t, root, "proc/meminfo", "MemTotal: 100 kB\nMemAvailable: 40 kB")
	fixture(t, root, "sys/class/hwmon/hwmon8/name", "k10temp")
	fixture(t, root, "sys/class/hwmon/hwmon8/temp1_label", "Tctl")
	fixture(t, root, "sys/class/hwmon/hwmon8/temp1_input", "42000")
	dev := "sys/devices/pci0000:00/0000:03:00.0"
	fixture(t, root, dev+"/vendor", "0x1002")
	fixture(t, root, dev+"/device", "0x7550")
	fixture(t, root, dev+"/gpu_busy_percent", "0")
	fixture(t, root, dev+"/mem_info_vram_total", "1000")
	fixture(t, root, dev+"/mem_info_vram_used", "500")
	fixture(t, root, dev+"/hwmon/hwmon9/name", "amdgpu")
	fixture(t, root, dev+"/hwmon/hwmon9/temp1_label", "edge")
	fixture(t, root, dev+"/hwmon/hwmon9/temp1_input", "52000")
	fixture(t, root, dev+"/hwmon/hwmon9/temp2_label", "junction")
	fixture(t, root, dev+"/hwmon/hwmon9/temp2_input", "65000")
	os.MkdirAll(filepath.Join(root, "sys/class/drm/card7"), 0700)
	if e := os.Symlink(filepath.Join(root, dev), filepath.Join(root, "sys/class/drm/card7/device")); e != nil {
		t.Fatal(e)
	}
	first := l.Sample(context.Background(), now.Add(time.Second))
	if *first.CPUTemperatureC != 42 || first.CPUTemperatureSensor != "k10temp:Tctl" || first.CPUUsagePercent != nil || len(first.GPUs) != 1 {
		t.Fatal(first)
	}
	g := first.GPUs[0]
	if g.ID != "pci-0000:03:00.0" || *g.UsagePercent != 0 || *g.TemperatureC != 52 || *g.HotspotTemperatureC != 65 || *g.VRAMUsagePercent != 50 {
		t.Fatal(g)
	}
	fixture(t, root, "proc/stat", "cpu 50 0 0 150 0 0 0 0")
	second := l.Sample(context.Background(), now.Add(2*time.Second))
	if second.CPUUsagePercent == nil || math.Abs(*second.CPUUsagePercent-50) > 0.01 {
		t.Fatal("real deltas")
	}
	fixture(t, root, "sys/class/hwmon/hwmon8/temp2_label", "Tdie")
	fixture(t, root, "sys/class/hwmon/hwmon8/temp2_input", "39000")
	temp, label := l.cpuTemperature()
	if *temp != 39 || label != "k10temp:Tdie" {
		t.Fatal("Tdie preference")
	}
}
func TestHubBoundedConcurrentConsumers(t *testing.T) {
	h := NewHub(Snapshot{APIVersion: 1})
	slow, remove := h.Subscribe()
	defer remove()
	var wg sync.WaitGroup
	for i := 0; i < 20; i++ {
		wg.Go(func() {
			c, cancel := h.Subscribe()
			defer cancel()
			for j := 0; j < 100; j++ {
				h.Publish(Snapshot{APIVersion: 1})
				select {
				case <-c:
				default:
				}
			}
		})
	}
	wg.Wait()
	h.Publish(Snapshot{APIVersion: 7})
	if len(slow) != 1 || (<-slow).APIVersion != 7 {
		t.Fatal("unbounded or stale queue")
	}
}
