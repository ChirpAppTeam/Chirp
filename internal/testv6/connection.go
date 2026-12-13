package testv6

import (
	"bytes"
	"errors"
	"net"
	"sync"

	"github.com/gorilla/websocket"
)

// net/http2 owns the HTTP/2 stream windows and multiplexing. Only the shared
// Rust core touches TLS records. Serialize drain and write in TLS record order.
type rustConn struct {
	net.Conn
	ws    *websocket.Conn
	core  *Bridge
	plain bytes.Buffer
	send  sync.Mutex
}

func (c *rustConn) Read(p []byte) (int, error) {
	for c.plain.Len() == 0 {
		kind, data, err := c.ws.ReadMessage()
		if err != nil {
			return 0, err
		}
		if kind != websocket.BinaryMessage {
			return 0, errors.New("binary TLS record required")
		}
		c.send.Lock()
		plain, ok, err := c.core.exchange(21, data)
		if err == nil && !ok {
			err = errors.New("TLS record rejected")
		}
		if err == nil {
			var records []byte
			records, ok, err = c.core.exchange(22)
			if err == nil && !ok {
				err = errors.New("TLS drain rejected")
			}
			if err == nil && len(records) > 0 {
				err = c.ws.WriteMessage(websocket.BinaryMessage, records)
			}
		}
		c.send.Unlock()
		if err != nil {
			return 0, err
		}
		c.plain.Write(plain)
	}
	return c.plain.Read(p)
}
func (c *rustConn) Write(p []byte) (int, error) {
	c.send.Lock()
	defer c.send.Unlock()
	data, ok, err := c.core.exchange(23, p)
	if err != nil {
		return 0, err
	}
	if !ok {
		return 0, errors.New("TLS send rejected")
	}
	if len(data) > 0 {
		if err = c.ws.WriteMessage(websocket.BinaryMessage, data); err != nil {
			return 0, err
		}
	}
	return len(p), nil
}
