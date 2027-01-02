package relay

import (
	"encoding/binary"
	"encoding/json"
	"errors"
	"sync"
	"time"

	"github.com/gorilla/websocket"

	"dsh/accountservice/internal/obs"
)

const (
	chunkHTTPBody byte = 1
	chunkWSBinary byte = 2
	chunkWSText   byte = 3

	// Align with protocol-v1 10 MiB frame limit + 5B chunk header (GO-02).
	maxFrameBytes         = maxDownstreamFrameBytes + 5
	connectorWriteTimeout = 30 * time.Second
	wsPingInterval        = 20 * time.Second
	wsPongTimeout         = 60 * time.Second
)

type controlFrame struct {
	T          string     `json:"t"`
	ID         uint32     `json:"id"`
	Method     string     `json:"method,omitempty"`
	URL        string     `json:"url,omitempty"`
	Host       string     `json:"host,omitempty"`
	Headers    [][]string `json:"headers,omitempty"`
	Status     int        `json:"status,omitempty"`
	StatusText string     `json:"statusText,omitempty"`
	Message    string     `json:"message,omitempty"`
	Code       int        `json:"code,omitempty"`
	Reason     string     `json:"reason,omitempty"`
}

var (
	errNoConnector   = errors.New("no connector attached")
	errStreamLimit   = errors.New("stream limit reached")
	errQuotaExceeded = errors.New("quota exceeded")
	errSocketClosed  = errors.New("connector socket closed")
	errMissingHead   = errors.New("connector finished without a response head")
)

func encodeChunk(kind byte, id uint32, payload []byte) []byte {
	frame := make([]byte, 5+len(payload))
	frame[0] = kind
	binary.BigEndian.PutUint32(frame[1:5], id)
	copy(frame[5:], payload)
	return frame
}

func decodeChunk(frame []byte) (byte, uint32, []byte, bool) {
	if len(frame) < 5 {
		return 0, 0, nil, false
	}
	return frame[0], binary.BigEndian.Uint32(frame[1:5]), frame[5:], true
}

type stream interface {
	streamID() uint32
	owner() *connectorSocket
	fail(reason string)
}

type connectorSocket struct {
	id      string
	conn    *websocket.Conn
	writeMu sync.Mutex
	closed  bool
	private *privateWrites
}

func newConnectorSocket(id string, conn *websocket.Conn) *connectorSocket {
	return &connectorSocket{id: id, conn: conn}
}

func (c *connectorSocket) send(frame controlFrame) error {
	payload, err := json.Marshal(frame)
	if err != nil {
		return err
	}
	return c.write(websocket.TextMessage, payload)
}

// sendChunk zero-copy writes 5-byte stack header + raw payload via NextWriter.
func (c *connectorSocket) sendChunk(kind byte, id uint32, payload []byte) error {
	if c.private != nil {
		// One synchronous sender per stream: a ready stream occupies exactly one FIFO turn.
		<-c.private.enqueue()
		defer c.private.leave()
	}
	c.writeMu.Lock()
	defer c.writeMu.Unlock()
	if c.closed {
		return errSocketClosed
	}
	_ = c.conn.SetWriteDeadline(time.Now().Add(connectorWriteTimeout))
	w, err := c.conn.NextWriter(websocket.BinaryMessage)
	if err != nil {
		return err
	}
	var head [5]byte
	head[0] = kind
	binary.BigEndian.PutUint32(head[1:5], id)
	if _, err := w.Write(head[:]); err != nil {
		_ = w.Close()
		return err
	}
	if len(payload) > 0 {
		if _, err := w.Write(payload); err != nil {
			_ = w.Close()
			return err
		}
	}
	return w.Close()
}

func (c *connectorSocket) write(messageType int, payload []byte) error {
	c.writeMu.Lock()
	defer c.writeMu.Unlock()
	if c.closed {
		return errSocketClosed
	}
	_ = c.conn.SetWriteDeadline(time.Now().Add(connectorWriteTimeout))
	return c.conn.WriteMessage(messageType, payload)
}

func (c *connectorSocket) ping() error {
	c.writeMu.Lock()
	defer c.writeMu.Unlock()
	if c.closed {
		return errSocketClosed
	}
	return c.conn.WriteControl(websocket.PingMessage, nil, time.Now().Add(connectorWriteTimeout))
}

func (c *connectorSocket) close(code int, reason string) {
	if c.private != nil {
		// Revocation must interrupt even an in-flight write to a stalled connector.
		_ = c.conn.Close()
		return
	}
	c.writeMu.Lock()
	alreadyClosed := c.closed
	c.closed = true
	if !alreadyClosed {
		_ = c.conn.WriteControl(websocket.CloseMessage, websocket.FormatCloseMessage(code, truncateUTF8(reason, maxCloseReasonBytes)), time.Now().Add(connectorWriteTimeout))
	}
	c.writeMu.Unlock()
	_ = c.conn.Close()
}

type bridge struct {
	log           *obs.Logger
	mu            sync.Mutex
	instances     map[string]*instance
	quotas        *quotaLedger
	headTimeout   time.Duration
	wsOpenTimeout time.Duration
	maxStreams    int
}

func newBridge(log *obs.Logger, now func() time.Time) *bridge {
	return &bridge{
		log:           log,
		instances:     map[string]*instance{},
		quotas:        newQuotaLedger(now),
		headTimeout:   60 * time.Second,
		wsOpenTimeout: 15 * time.Second,
		maxStreams:    64,
	}
}

func (b *bridge) setQuota(id string, quota LeaseQuota) { b.quotas.set(id, quota) }

func (b *bridge) instanceFor(id string) *instance {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.instanceLocked(id)
}

func (b *bridge) instanceLocked(id string) *instance {
	if existing, ok := b.instances[id]; ok {
		return existing
	}
	created := &instance{id: id, maxStreams: b.maxStreams, quotas: b.quotas, nextStream: 1, streams: map[uint32]stream{}}
	b.instances[id] = created
	return created
}

func (b *bridge) lookup(id string) *instance {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.instances[id]
}

type instance struct {
	id         string
	maxStreams int
	quotas     *quotaLedger
	mu         sync.Mutex
	nextStream uint32
	connector  *connectorSocket
	streams    map[uint32]stream
}

// Install under the same lock order as cleanupIfIdle. No network I/O under either lock.
func (b *bridge) install(sock *connectorSocket) (*instance, *connectorSocket) {
	b.mu.Lock()
	defer b.mu.Unlock()
	i := b.instanceLocked(sock.id)
	i.mu.Lock()
	defer i.mu.Unlock()
	prev := i.connector
	i.connector = sock
	return i, prev
}

func (i *instance) detach(sock *connectorSocket) bool {
	i.mu.Lock()
	current := i.connector == sock
	if current {
		i.connector = nil
	}
	i.mu.Unlock()
	if current {
		i.failOwnedBy(sock, "connector-closed")
	}
	return current
}

func (i *instance) current() *connectorSocket {
	i.mu.Lock()
	defer i.mu.Unlock()
	return i.connector
}

func (i *instance) begin(kind streamKind) (stream, error) {
	i.mu.Lock()
	defer i.mu.Unlock()
	owner := i.connector
	if owner == nil {
		return nil, errNoConnector
	}
	if err := i.quotas.admit(i.id, len(i.streams), i.maxStreams); err != nil {
		return nil, err
	}
	id := i.nextStream
	i.nextStream++
	var created stream
	if kind == streamHTTP {
		created = newHTTPStream(id, owner)
	} else {
		created = newWSStream(id, owner)
	}
	i.streams[id] = created
	return created, nil
}

func (i *instance) get(id uint32, sock *connectorSocket) stream {
	i.mu.Lock()
	defer i.mu.Unlock()
	if held, ok := i.streams[id]; ok && held.owner() == sock {
		return held
	}
	return nil
}

func (i *instance) remove(id uint32) {
	i.mu.Lock()
	defer i.mu.Unlock()
	delete(i.streams, id)
}

func (i *instance) failOwnedBy(owner *connectorSocket, reason string) {
	i.mu.Lock()
	owned := make([]stream, 0, len(i.streams))
	for id, held := range i.streams {
		if held.owner() == owner {
			delete(i.streams, id)
			owned = append(owned, held)
		}
	}
	i.mu.Unlock()
	for _, held := range owned {
		held.fail(reason)
	}
}

func (b *bridge) serveConnector(sock *connectorSocket) {
	inst, prev := b.install(sock)
	b.runConnector(inst, sock, prev)
}

func (b *bridge) runConnector(inst *instance, sock, prev *connectorSocket) {
	replaced := prev != nil
	if replaced {
		inst.failOwnedBy(prev, "connector-replaced")
		prev.close(websocket.CloseNormalClosure, "replaced")
	}
	if sock.private != nil {
		b.log.Info("宿主反向连接已附挂", "instance", sock.id, "replaced", replaced)
	} else {
		b.log.Info("connector attached", "instance", sock.id, "replaced", replaced)
	}
	defer b.detach(inst, sock)
	sock.conn.SetReadLimit(maxFrameBytes)
	_ = sock.conn.SetReadDeadline(time.Now().Add(wsPongTimeout))
	sock.conn.SetPongHandler(func(string) error {
		return sock.conn.SetReadDeadline(time.Now().Add(wsPongTimeout))
	})
	stopPing := make(chan struct{})
	defer close(stopPing)
	go func() {
		ticker := time.NewTicker(wsPingInterval)
		defer ticker.Stop()
		for {
			select {
			case <-ticker.C:
				if err := sock.ping(); err != nil {
					return
				}
			case <-stopPing:
				return
			}
		}
	}()
	for {
		mt, payload, err := sock.read(sock.conn, maxFrameBytes)
		if err != nil {
			if sock.private == nil && inst.current() == sock && !websocket.IsCloseError(err, websocket.CloseNormalClosure, websocket.CloseGoingAway) {
				b.log.Warn("connector read failed", "instance", sock.id, "detail", err.Error())
			}
			return
		}
		_ = sock.conn.SetReadDeadline(time.Now().Add(wsPongTimeout))
		if mt == websocket.TextMessage {
			b.onControl(inst, sock, payload)
		} else if mt == websocket.BinaryMessage {
			b.onPayload(inst, sock, payload)
		}
		sock.readDone(payload)
	}
}

func (b *bridge) detach(inst *instance, sock *connectorSocket) {
	if inst.detach(sock) {
		if sock.private != nil {
			b.log.Info("宿主反向连接已断开", "instance", sock.id)
		} else {
			b.log.Info("connector detached", "instance", sock.id)
		}
	}
	b.cleanupIfIdle(inst)
}

// evict disconnects active connector and clears quotas on lease release (GO-03).
func (b *bridge) evict(id, reason string) {
	if inst := b.lookup(id); inst != nil {
		inst.mu.Lock()
		active := inst.connector
		inst.connector = nil
		inst.mu.Unlock()
		if active != nil {
			inst.failOwnedBy(active, reason)
			active.close(websocket.CloseNormalClosure, reason)
		}
		b.cleanupIfIdle(inst)
	}
	b.quotas.remove(id)
}

// cleanupIfIdle deletes idle instances under fixed lock order b.mu -> inst.mu (CE-20).
func (b *bridge) cleanupIfIdle(inst *instance) {
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.instances[inst.id] != inst {
		return
	}
	inst.mu.Lock()
	idle := inst.connector == nil && len(inst.streams) == 0
	inst.mu.Unlock()
	if idle {
		delete(b.instances, inst.id)
	}
}

func (b *bridge) onControl(inst *instance, sock *connectorSocket, raw []byte) {
	var f controlFrame
	if err := json.Unmarshal(raw, &f); err != nil {
		b.log.Warn("unparsable control frame", "instance", sock.id, "bytes", len(raw))
		return
	}
	if sock.private != nil {
		f.Message = ""
		f.Reason = truncateUTF8(f.Reason, maxCloseReasonBytes)
	}
	held := inst.get(f.ID, sock)
	switch f.T {
	case "res":
		if t, ok := held.(*httpStream); ok {
			t.resolveHead(headResult{status: f.Status, headers: f.Headers})
		}
	case "fin":
		if t, ok := held.(*httpStream); ok {
			t.resolveHead(headResult{err: errMissingHead})
			inst.remove(f.ID)
			t.finish(nil)
		}
	case "fail":
		msg := f.Message
		if msg == "" {
			msg = "connector-failed"
		}
		switch t := held.(type) {
		case *httpStream:
			inst.remove(f.ID)
			t.resolveHead(headResult{err: errors.New(msg)})
			t.finish(errors.New(msg))
		case *wsStream:
			inst.remove(f.ID)
			t.fail(msg)
		}
	case "ws-accept":
		if t, ok := held.(*wsStream); ok {
			t.resolveVerdict(true)
		}
	case "ws-fail":
		if t, ok := held.(*wsStream); ok {
			inst.remove(f.ID)
			b.log.Warn("connector refused the upgrade", "instance", sock.id, "message", f.Message)
			t.fail(f.Message)
		}
	case "ws-close":
		if t, ok := held.(*wsStream); ok {
			inst.remove(f.ID)
			t.closeWith(f.Code, f.Reason)
		}
	case "close":
		switch t := held.(type) {
		case *wsStream:
			inst.remove(f.ID)
			t.closeWith(websocket.CloseNormalClosure, f.Reason)
		case *httpStream:
			inst.remove(f.ID)
			err := errors.New("connector-cancelled")
			t.resolveHead(headResult{err: err})
			t.finish(err)
		}
	default:
		if sock.private == nil {
			b.log.Warn("unknown control frame", "instance", sock.id, "verb", f.T)
		}
	}
}

func (b *bridge) onPayload(inst *instance, sock *connectorSocket, raw []byte) {
	kind, id, payload, ok := decodeChunk(raw)
	if !ok {
		return
	}
	held := inst.get(id, sock)
	switch kind {
	case chunkHTTPBody:
		if t, ok := held.(*httpStream); ok {
			t.push(payload)
		}
	case chunkWSBinary, chunkWSText:
		if t, ok := held.(*wsStream); ok {
			t.push(kind, payload)
		}
	}
}
