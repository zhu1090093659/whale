package relay

import (
	"io"
	"sync"
	"sync/atomic"

	"github.com/gorilla/websocket"
)

// Shared across all private connectors and their streams. Count backed capacity,
// not just the visible length of a slice. Socket buffers are separate, bounded
// by stream/host limits; no queue can borrow unbounded space from a slow peer.
const privateBufferLimit = 128 << 20

type byteBudget struct{ used atomic.Int64 }

func (b *byteBudget) reserve(n int) bool {
	for {
		old := b.used.Load()
		if int64(n) > privateBufferLimit-old {
			return false
		}
		if b.used.CompareAndSwap(old, old+int64(n)) {
			return true
		}
	}
}
func (b *byteBudget) release(n int) { b.used.Add(-int64(n)) }

// At most one waiting ticket per reader. A fast stream cannot enqueue a second
// frame until it has written its first and given every waiter a turn.
type privateWrites struct {
	budget *byteBudget
	mu     sync.Mutex
	turns  []chan struct{}
}

func (q *privateWrites) enqueue() <-chan struct{} {
	ready := make(chan struct{})
	q.mu.Lock()
	defer q.mu.Unlock()
	q.turns = append(q.turns, ready)
	if len(q.turns) == 1 {
		close(ready)
	}
	return ready
}
func (q *privateWrites) leave() {
	q.mu.Lock()
	q.turns[0] = nil
	q.turns = q.turns[1:]
	if len(q.turns) > 0 {
		close(q.turns[0])
	}
	q.mu.Unlock()
}

// Do not wait for an entire 10 MiB message before checking the aggregate cap.
// An incomplete frame cannot pin more than its actual buffer between reads.
func (c *connectorSocket) read(conn *websocket.Conn, limit int) (int, []byte, error) {
	if c.private == nil {
		return conn.ReadMessage()
	}
	mt, r, err := conn.NextReader()
	if err != nil {
		return 0, nil, err
	}
	b := c.private.budget
	var buf []byte
	for {
		if len(buf) == cap(buf) {
			size := min(limit+1, max(1<<10, cap(buf)*2))
			if !b.reserve(size) {
				b.release(cap(buf))
				return 0, nil, errStreamLimit
			}
			next := make([]byte, len(buf), size)
			copy(next, buf)
			b.release(cap(buf))
			buf = next
		}
		n, err := r.Read(buf[len(buf):cap(buf)])
		buf = buf[:len(buf)+n]
		if len(buf) > limit {
			err = errStreamLimit
		}
		if err == io.EOF {
			return mt, buf, nil
		}
		if err != nil {
			b.release(cap(buf))
			return 0, nil, err
		}
	}
}

func (c *connectorSocket) readDone(buf []byte) {
	if c.private != nil {
		c.private.budget.release(cap(buf))
	}
}

// A connector reader may have captured a stream just before it was removed.
// Serialize final disposal against the last enqueue and return all its credits.
func (s *wsStream) dispose() {
	s.closeEnded()
	if s.socket == nil || s.socket.private == nil {
		return
	}
	s.queueMu.Lock()
	defer s.queueMu.Unlock()
	s.disposed = true
	s.socket.private.budget.release(s.retained)
	s.retained = 0
}

func (s *wsStream) releaseFrame(p []byte) {
	if s.socket.private == nil {
		return
	}
	s.queueMu.Lock()
	defer s.queueMu.Unlock()
	s.retained -= cap(p)
	s.socket.private.budget.release(cap(p))
}
