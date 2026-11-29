package telemetry

import (
	"encoding/csv"
	"fmt"
	"io"
	"math"
	"strconv"
	"strings"
	"time"
)

type CPUCounters struct{ Total, Idle uint64 }

func ParseCPU(data string) (CPUCounters, error) {
	fields := strings.Fields(strings.SplitN(data, "\n", 2)[0])
	var c CPUCounters
	if len(fields) < 9 || fields[0] != "cpu" {
		return c, fmt.Errorf("invalid CPU counters")
	}
	// guest and guest_nice are already included in user/nice. Only sum the first eight counters.
	for i := 1; i <= 8; i++ {
		v, err := strconv.ParseUint(fields[i], 10, 64)
		if err != nil || math.MaxUint64-c.Total < v {
			return CPUCounters{}, fmt.Errorf("invalid CPU counter")
		}
		c.Total += v
		if i == 4 || i == 5 {
			c.Idle += v
		}
	}
	return c, nil
}

func CPUUsage(previous, current CPUCounters) *float64 {
	if current.Total <= previous.Total || current.Idle < previous.Idle {
		return nil
	}
	total, idle := current.Total-previous.Total, current.Idle-previous.Idle
	if idle > total {
		return nil
	}
	return Percent(total-idle, total)
}

func ParseMemory(data string) (total, available, used *uint64, percent *float64) {
	values := map[string]uint64{}
	for _, line := range strings.Split(data, "\n") {
		f := strings.Fields(line)
		if len(f) != 3 || f[2] != "kB" {
			continue
		}
		v, e := strconv.ParseUint(f[1], 10, 64)
		if e == nil && v <= math.MaxUint64/1024 {
			values[strings.TrimSuffix(f[0], ":")] = v * 1024
		}
	}
	t, ok := values["MemTotal"]
	if !ok || t == 0 {
		return
	}
	total = &t
	a, ok := values["MemAvailable"]
	if !ok {
		return
	} // Older/malformed providers remain explicitly unavailable.
	if a > t {
		return
	}
	available = &a
	u := t - a
	used = &u
	percent = Percent(u, t)
	return
}

type NetworkCounters struct{ RX, TX uint64 }

func ParseNetwork(data, name string) (NetworkCounters, bool) {
	for _, line := range strings.Split(data, "\n") {
		parts := strings.SplitN(line, ":", 2)
		if len(parts) != 2 || strings.TrimSpace(parts[0]) != name {
			continue
		}
		f := strings.Fields(parts[1])
		if len(f) < 16 {
			return NetworkCounters{}, false
		}
		rx, e := strconv.ParseUint(f[0], 10, 64)
		tx, e2 := strconv.ParseUint(f[8], 10, 64)
		return NetworkCounters{rx, tx}, e == nil && e2 == nil
	}
	return NetworkCounters{}, false
}
func NetworkRates(previous, current NetworkCounters, elapsed time.Duration) (rx, tx *float64) {
	if elapsed <= 0 || elapsed > 10*time.Second {
		return
	}
	seconds := elapsed.Seconds()
	if current.RX >= previous.RX {
		v := float64(current.RX-previous.RX) / seconds
		rx = &v
	}
	if current.TX >= previous.TX {
		v := float64(current.TX-previous.TX) / seconds
		tx = &v
	}
	return
}
func Number(text string, min, max float64) *float64 {
	v, e := strconv.ParseFloat(strings.TrimSpace(text), 64)
	if e != nil || math.IsNaN(v) || math.IsInf(v, 0) || v < min || v > max {
		return nil
	}
	return &v
}
func ParseNVIDIA(data string) []GPU {
	result := []GPU{}
	r := csv.NewReader(strings.NewReader(data))
	r.FieldsPerRecord = 6
	r.TrimLeadingSpace = true
	for len(result) < 16 {
		row, e := r.Read()
		if e == io.EOF {
			break
		}
		if e != nil {
			break
		}
		id := strings.ToLower(strings.TrimSpace(row[0]))
		if len(id) == 16 && strings.HasPrefix(id, "00000000:") {
			id = id[4:]
		}
		if len(id) != 12 || id[4] != ':' || id[7] != ':' || id[10] != '.' {
			continue
		}
		valid := true
		for _, c := range strings.ReplaceAll(strings.ReplaceAll(id, ":", ""), ".", "") {
			if !strings.ContainsRune("0123456789abcdef", c) {
				valid = false
			}
		}
		if !valid {
			continue
		}
		g := GPU{ID: "pci-" + id, Name: strings.TrimSpace(row[1]), UsagePercent: Number(row[2], 0, 100), TemperatureC: Number(row[3], -50, 200)}
		u, t := Number(row[4], 0, 1e8), Number(row[5], 0, 1e8)
		if u != nil {
			n := uint64(*u * 1048576)
			g.VRAMUsedBytes = &n
		}
		if t != nil {
			n := uint64(*t * 1048576)
			g.VRAMTotalBytes = &n
		}
		if g.VRAMUsedBytes != nil && g.VRAMTotalBytes != nil {
			g.VRAMUsagePercent = Percent(*g.VRAMUsedBytes, *g.VRAMTotalBytes)
		}
		result = append(result, g)
	}
	return result
}
