package telemetry

import (
	"context"
	"sync"
	"time"
)

// Hub publishes immutable snapshots. Each consumer has one replaceable slot, never an unbounded queue.
type Hub struct {
	mu          sync.Mutex
	latest      Snapshot
	subscribers map[chan Snapshot]struct{}
}

func NewHub(initial Snapshot) *Hub {
	return &Hub{latest: initial, subscribers: map[chan Snapshot]struct{}{}}
}
func (h *Hub) Latest() Snapshot { h.mu.Lock(); defer h.mu.Unlock(); return h.latest }
func (h *Hub) Publish(s Snapshot) {
	h.mu.Lock()
	defer h.mu.Unlock()
	h.latest = s
	for c := range h.subscribers {
		select {
		case <-c:
		default:
		}
		select {
		case c <- s:
		default:
		}
	}
}
func (h *Hub) Subscribe() (<-chan Snapshot, func()) {
	h.mu.Lock()
	defer h.mu.Unlock()
	c := make(chan Snapshot, 1)
	h.subscribers[c] = struct{}{}
	c <- h.latest
	return c, func() { h.mu.Lock(); defer h.mu.Unlock(); delete(h.subscribers, c) }
}
func (h *Hub) Collect(ctx context.Context, provider *Linux) {
	ticker := time.NewTicker(time.Second)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case now := <-ticker.C:
			h.Publish(provider.Sample(ctx, now))
		}
	}
}
