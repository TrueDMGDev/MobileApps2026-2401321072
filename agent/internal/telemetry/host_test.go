package telemetry

import (
	"context"
	"encoding/json"
	"os"
	"testing"
	"time"
)

// Opt-in evidence capture reads only this host's proc/sys sources; no sockets or hardware tuning.
func TestHostReadOnlyEvidence(t *testing.T) {
	path := os.Getenv("DECKLINE_HOST_EVIDENCE")
	if path == "" {
		t.Skip("opt-in host evidence capture")
	}
	l := Linux{}
	ctx := context.Background()
	records := []map[string]any{}
	for i := 0; i < 8; i++ {
		s := l.Sample(ctx, time.Now())
		raw := map[string]string{}
		for _, p := range []string{"/proc/stat", "/proc/meminfo", "/proc/net/dev", "/proc/net/route", "/sys/class/drm/card0/device/gpu_busy_percent", "/sys/class/drm/card0/device/mem_info_vram_used", "/sys/class/drm/card0/device/mem_info_vram_total", "/sys/class/hwmon/hwmon1/temp1_input"} {
			if b, e := os.ReadFile(p); e == nil {
				raw[p] = string(b)
			}
		}
		records = append(records, map[string]any{"snapshot": s, "independentSources": raw})
		if s.MemoryUsedBytes == nil || s.MemoryUsagePercent == nil {
			t.Fatal("RAM unavailable on acceptance host")
		}
		if i > 0 && (s.CPUUsagePercent == nil || s.NetworkDownloadBytesPerSecond == nil) {
			t.Fatal("CPU or physical network rate unavailable")
		}
		if len(s.GPUs) == 0 {
			t.Fatal("GPU unavailable on acceptance host")
		}
		time.Sleep(time.Second)
	}
	b, e := json.MarshalIndent(records, "", "  ")
	if e != nil {
		t.Fatal(e)
	}
	if e = os.WriteFile(path, b, 0600); e != nil {
		t.Fatal(e)
	}
}
