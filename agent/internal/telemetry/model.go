// Package telemetry collects nullable observations; it never substitutes missing values with zero.
package telemetry

import "time"

type GPU struct {
	ID                  string   `json:"id"`
	Name                string   `json:"name"`
	UsagePercent        *float64 `json:"usagePercent"`
	TemperatureC        *float64 `json:"temperatureC"`
	HotspotTemperatureC *float64 `json:"hotspotTemperatureC"`
	VRAMUsedBytes       *uint64  `json:"vramUsedBytes"`
	VRAMTotalBytes      *uint64  `json:"vramTotalBytes"`
	VRAMUsagePercent    *float64 `json:"vramUsagePercent"`
}

type Snapshot struct {
	Type                          string    `json:"type"`
	APIVersion                    int       `json:"apiVersion"`
	Timestamp                     time.Time `json:"timestamp"`
	CPUUsagePercent               *float64  `json:"cpuUsagePercent"`
	CPUTemperatureC               *float64  `json:"cpuTemperatureC"`
	CPUTemperatureSensor          string    `json:"cpuTemperatureSensor,omitempty"`
	MemoryUsedBytes               *uint64   `json:"memoryUsedBytes"`
	MemoryTotalBytes              *uint64   `json:"memoryTotalBytes"`
	MemoryAvailableBytes          *uint64   `json:"memoryAvailableBytes"`
	MemoryUsagePercent            *float64  `json:"memoryUsagePercent"`
	NetworkInterface              string    `json:"networkInterface,omitempty"`
	NetworkDownloadBytesPerSecond *float64  `json:"networkDownloadBytesPerSecond"`
	NetworkUploadBytesPerSecond   *float64  `json:"networkUploadBytesPerSecond"`
	GPUs                          []GPU     `json:"gpus"`
}

func Percent(used, total uint64) *float64 {
	if total == 0 || used > total {
		return nil
	}
	v := 100 * float64(used) / float64(total)
	return &v
}
