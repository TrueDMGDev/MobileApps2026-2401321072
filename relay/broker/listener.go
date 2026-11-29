package broker

import (
	"net"
	"sync"
)

// LimitListener caps accepted HTTP connections, including unauthenticated headers and
// upgraded WebSockets. Excess sockets are closed before net/http starts a goroutine.
func LimitListener(inner net.Listener, maximum int) net.Listener {
	return &limitedListener{Listener: inner, slots: make(chan struct{}, maximum)}
}

type limitedListener struct {
	net.Listener
	slots chan struct{}
}

func (l *limitedListener) Accept() (net.Conn, error) {
	for {
		c, e := l.Listener.Accept()
		if e != nil {
			return nil, e
		}
		select {
		case l.slots <- struct{}{}:
			return &limitedConn{Conn: c, release: func() { <-l.slots }}, nil
		default:
			c.Close()
		}
	}
}

type limitedConn struct {
	net.Conn
	once    sync.Once
	release func()
}

func (c *limitedConn) Close() error { e := c.Conn.Close(); c.once.Do(c.release); return e }
