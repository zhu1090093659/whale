package relay

import (
	"errors"
	"io"
	"net/http"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"time"
	"unicode/utf8"

	"github.com/gorilla/websocket"
)

const (
	streamQueueDepth        = 256
	maxStreamQueuedBytes    = 16 << 20
	uploadChunkBytes        = 32 << 10
	maxCloseReasonBytes     = 123
	maxDownstreamFrameBytes = 10 << 20
)

var (
	uploadBufPool          = sync.Pool{New: func() any { b := make([]byte, uploadChunkBytes); return &b }}
	droppedResponseHeaders = map[string]bool{"connection": true, "keep-alive": true, "transfer-encoding": true, "upgrade": true, "content-length": true}
)

type streamKind int

const (
	streamHTTP streamKind = iota + 1
	streamSocket
)

type streamBase struct {
	id        uint32
	socket    *connectorSocket
	endOnce   sync.Once
	closeOnce sync.Once
	ended     chan struct{}
}

func (b *streamBase) streamID() uint32        { return b.id }
func (b *streamBase) owner() *connectorSocket { return b.socket }
func (b *streamBase) closeEnded()             { b.closeOnce.Do(func() { close(b.ended) }) }
func (b *streamBase) sendClose(reason string) {
	_ = b.socket.send(controlFrame{T: "close", ID: b.id, Reason: reason})
}

type headResult struct {
	status  int
	headers [][]string
	err     error
}
type bodyEvent struct {
	data []byte
	err  error
	done bool
}
type httpStream struct {
	streamBase
	headOnce sync.Once
	head     chan headResult
	events   chan bodyEvent
	abort    chan error
}

func newHTTPStream(id uint32, owner *connectorSocket) *httpStream {
	return &httpStream{
		streamBase: streamBase{id: id, socket: owner, ended: make(chan struct{})},
		head:       make(chan headResult, 1), events: make(chan bodyEvent, streamQueueDepth), abort: make(chan error, 1),
	}
}
func (s *httpStream) resolveHead(r headResult) { s.headOnce.Do(func() { s.head <- r }) }
func (s *httpStream) push(p []byte) {
	select {
	case s.events <- bodyEvent{data: p}:
	case <-s.ended:
	}
}
func (s *httpStream) finish(err error) {
	s.endOnce.Do(func() {
		select {
		case s.events <- bodyEvent{done: true, err: err}:
		case <-s.ended:
		}
		s.closeEnded()
	})
}
func (s *httpStream) fail(reason string) {
	err := errors.New(reason)
	s.resolveHead(headResult{err: err})
	s.closeEnded()
	select {
	case s.abort <- err:
	default:
	}
}

type wsEvent struct {
	kind    byte
	payload []byte
	code    int
	reason  string
}
type wsStream struct {
	streamBase
	verdictOnce sync.Once
	verdict     chan bool
	events      chan wsEvent
	abort       chan wsEvent
	queuedBytes atomic.Int64
	queueMu     sync.Mutex
	retained    int
	disposed    bool
}

func newWSStream(id uint32, owner *connectorSocket) *wsStream {
	return &wsStream{
		streamBase: streamBase{id: id, socket: owner, ended: make(chan struct{})},
		verdict:    make(chan bool, 1), events: make(chan wsEvent, streamQueueDepth), abort: make(chan wsEvent, 1),
	}
}
func (s *wsStream) resolveVerdict(ok bool) { s.verdictOnce.Do(func() { s.verdict <- ok }) }
func (s *wsStream) push(kind byte, p []byte) {
	if s.socket != nil && s.socket.private != nil {
		s.queueMu.Lock()
		defer s.queueMu.Unlock()
		if s.disposed {
			return
		}
		if cap(p)+s.retained > maxStreamQueuedBytes || !s.socket.private.budget.reserve(cap(p)) {
			s.fail("downstream-slow")
			return
		}
		s.retained += cap(p)
	}
	if s.queuedBytes.Add(int64(len(p))) <= maxStreamQueuedBytes {
		select {
		case s.events <- wsEvent{kind: kind, payload: p}:
			return
		case <-s.ended:
		default:
		}
	}
	s.queuedBytes.Add(-int64(len(p)))
	if s.socket != nil && s.socket.private != nil {
		s.retained -= cap(p)
		s.socket.private.budget.release(cap(p))
	}
	s.fail("downstream-slow")
}
func (s *wsStream) closeWith(code int, reason string) {
	s.endOnce.Do(func() {
		select {
		case s.events <- wsEvent{code: code, reason: reason}:
		case <-s.ended:
		default:
			s.fail("downstream-slow")
		}
		s.closeEnded()
	})
}
func (s *wsStream) fail(reason string) {
	s.resolveVerdict(false)
	s.closeEnded()
	select {
	case s.abort <- wsEvent{code: websocket.CloseInternalServerErr, reason: reason}:
	default:
	}
}

func (s *Server) serveDownstreamHTTP(w http.ResponseWriter, r *http.Request, inst *instance) {
	opened, err := inst.begin(streamHTTP)
	if err != nil {
		writeStreamRefusal(w, err)
		return
	}
	st := opened.(*httpStream)
	defer func() { inst.remove(st.id); st.closeEnded(); s.bridge.cleanupIfIdle(inst) }()

	if st.socket.send(controlFrame{T: "req", ID: st.id, Method: r.Method, URL: r.URL.RequestURI(), Host: r.Host, Headers: headerPairs(r.Header)}) != nil {
		writeErr(w, http.StatusBadGateway, errorCodeBridgeLost)
		return
	}
	stopUpload := make(chan struct{})
	defer close(stopUpload)
	go s.pumpRequestBody(st, r.Body, stopUpload)

	headTimer := time.NewTimer(s.bridge.headTimeout)
	defer headTimer.Stop()
	var head headResult
	select {
	case head = <-st.head:
	case <-headTimer.C:
		st.sendClose("head-timeout")
		writeErr(w, http.StatusGatewayTimeout, errorCodeBridgeTimeout)
		return
	case <-r.Context().Done():
		st.sendClose("client-cancelled")
		return
	}
	if head.err != nil {
		writeErr(w, http.StatusBadGateway, errorCodeBridgeLost)
		return
	}
	status := head.status
	if status < 200 || status > 599 {
		status = http.StatusBadGateway
	}
	for _, pair := range head.headers {
		if len(pair) == 2 && pair[0] != "" && !droppedResponseHeaders[strings.ToLower(pair[0])] {
			w.Header().Add(pair[0], pair[1])
		}
	}
	w.Header().Set(transportHeader, "bridge")
	w.WriteHeader(status)
	if status == http.StatusNoContent || status == http.StatusNotModified {
		return
	}
	flusher, _ := w.(http.Flusher)
	if flusher != nil {
		flusher.Flush()
	}
	for {
		select {
		case ev := <-st.events:
			if ev.done {
				if ev.err != nil {
					panic(http.ErrAbortHandler)
				}
				return
			}
			if _, err := w.Write(ev.data); err != nil {
				st.sendClose("client-cancelled")
				return
			}
			s.bridge.quotas.record(inst.id, len(ev.data))
			if flusher != nil {
				flusher.Flush()
			}
		case <-st.abort:
			panic(http.ErrAbortHandler)
		case <-r.Context().Done():
			st.sendClose("client-cancelled")
			return
		}
	}
}

func (s *Server) pumpRequestBody(st *httpStream, body io.ReadCloser, stop <-chan struct{}) {
	bufPtr := uploadBufPool.Get().(*[]byte)
	buf := *bufPtr
	defer uploadBufPool.Put(bufPtr)
	stopped := func() bool {
		select {
		case <-stop:
			return true
		default:
			return false
		}
	}
	for !stopped() {
		n, err := body.Read(buf)
		if n > 0 && (stopped() || st.socket.sendChunk(chunkHTTPBody, st.id, buf[:n]) != nil) {
			return
		}
		if err != nil {
			if errors.Is(err, io.EOF) {
				_ = st.socket.send(controlFrame{T: "end", ID: st.id})
			} else if !stopped() {
				st.sendClose("upload: " + err.Error())
			}
			return
		}
	}
}

func (s *Server) serveDownstreamSocket(w http.ResponseWriter, r *http.Request, inst *instance) {
	opened, err := inst.begin(streamSocket)
	if err != nil {
		writeStreamRefusal(w, err)
		return
	}
	st := opened.(*wsStream)
	defer func() { inst.remove(st.id); st.dispose(); s.bridge.cleanupIfIdle(inst) }()

	if st.socket.send(controlFrame{T: "ws-open", ID: st.id, URL: r.URL.RequestURI(), Host: r.Host, Headers: headerPairs(r.Header)}) != nil {
		writeErr(w, http.StatusBadGateway, errorCodeBridgeLost)
		return
	}
	timer := time.NewTimer(s.bridge.wsOpenTimeout)
	defer timer.Stop()
	select {
	case accepted := <-st.verdict:
		if !accepted {
			writeErr(w, http.StatusBadGateway, errorCodeBridgeRefused)
			return
		}
	case <-timer.C:
		st.sendClose("ws-open-timeout")
		writeErr(w, http.StatusBadGateway, errorCodeBridgeTimeout)
		return
	case <-r.Context().Done():
		st.sendClose("client-cancelled")
		return
	}

	conn, err := s.upgrader.Upgrade(w, r, nil)
	if err != nil {
		st.sendClose("downstream-upgrade-failed")
		s.log.Warn("downstream upgrade failed", "instance", inst.id, "detail", err.Error())
		return
	}
	defer func() { _ = conn.Close() }()
	conn.SetReadLimit(maxDownstreamFrameBytes)
	_ = conn.SetReadDeadline(time.Now().Add(wsPongTimeout))
	conn.SetPongHandler(func(string) error {
		return conn.SetReadDeadline(time.Now().Add(wsPongTimeout))
	})
	var writeMu sync.Mutex
	writeFrame := func(kind byte, payload []byte) error {
		writeMu.Lock()
		defer writeMu.Unlock()
		return writeDownstreamFrame(conn, kind, payload)
	}
	writePing := func() error {
		writeMu.Lock()
		defer writeMu.Unlock()
		return conn.WriteControl(websocket.PingMessage, nil, time.Now().Add(connectorWriteTimeout))
	}
	writeClose := func(code int, reason string) {
		writeMu.Lock()
		defer writeMu.Unlock()
		writeDownstreamClose(conn, code, reason)
	}

	stopPing := make(chan struct{})
	defer close(stopPing)
	go func() {
		ticker := time.NewTicker(wsPingInterval)
		defer ticker.Stop()
		for {
			select {
			case <-ticker.C:
				if err := writePing(); err != nil {
					return
				}
			case <-stopPing:
				return
			}
		}
	}()

	done := make(chan struct{})
	go func() {
		defer close(done)
		for {
			mt, payload, err := st.socket.read(conn, maxDownstreamFrameBytes)
			if err != nil {
				return
			}
			_ = conn.SetReadDeadline(time.Now().Add(wsPongTimeout))
			kind := chunkWSBinary
			if mt == websocket.TextMessage {
				kind = chunkWSText
			}
			err = st.socket.sendChunk(kind, st.id, payload)
			st.socket.readDone(payload)
			if err != nil {
				return
			}
		}
	}()
	for {
		select {
		case ev := <-st.abort:
			if ev.reason == "downstream-slow" {
				st.sendClose(ev.reason)
			}
			writeClose(ev.code, ev.reason)
			return
		default:
		}
		select {
		case ev := <-st.events:
			if ev.kind == 0 {
				writeClose(ev.code, ev.reason)
				return
			}
			st.queuedBytes.Add(-int64(len(ev.payload)))
			err = writeFrame(ev.kind, ev.payload)
			st.releaseFrame(ev.payload)
			if err != nil {
				st.sendClose("downstream-closed")
				return
			}
			s.bridge.quotas.record(inst.id, len(ev.payload))
		case ev := <-st.abort:
			if ev.reason == "downstream-slow" {
				st.sendClose(ev.reason)
			}
			writeClose(ev.code, ev.reason)
			return
		case <-done:
			st.sendClose("downstream-closed")
			return
		}
	}
}

func writeDownstreamFrame(conn *websocket.Conn, kind byte, payload []byte) error {
	mt := websocket.BinaryMessage
	if kind == chunkWSText {
		mt = websocket.TextMessage
	}
	_ = conn.SetWriteDeadline(time.Now().Add(connectorWriteTimeout))
	return conn.WriteMessage(mt, payload)
}

func writeDownstreamClose(conn *websocket.Conn, code int, reason string) {
	_ = conn.WriteControl(websocket.CloseMessage, websocket.FormatCloseMessage(downstreamCloseCode(code), truncateUTF8(reason, maxCloseReasonBytes)), time.Now().Add(connectorWriteTimeout))
}

// truncateUTF8 truncates text to <= maxBytes on UTF-8 rune boundaries (GO-02).
func truncateUTF8(text string, maxBytes int) string {
	if maxBytes <= 0 {
		return ""
	}
	if len(text) <= maxBytes && utf8.ValidString(text) {
		return text
	}
	out := make([]byte, 0, min(len(text), maxBytes))
	for i := 0; i < len(text); {
		r, size := utf8.DecodeRuneInString(text[i:])
		if r == utf8.RuneError && size == 1 {
			i++
			continue
		}
		if len(out)+size > maxBytes {
			break
		}
		out = append(out, text[i:i+size]...)
		i += size
	}
	return string(out)
}

func downstreamCloseCode(code int) int {
	switch {
	case code >= 1000 && code <= 1003, code >= 1007 && code <= 1014, code >= 3000 && code <= 4999:
		return code
	default:
		return websocket.CloseInternalServerErr
	}
}

func writeStreamRefusal(w http.ResponseWriter, err error) {
	switch {
	case errors.Is(err, errStreamLimit):
		writeErr(w, http.StatusTooManyRequests, errorCodeStreamLimit)
	case errors.Is(err, errQuotaExceeded):
		writeErr(w, http.StatusTooManyRequests, errorCodeQuotaExceeded)
	case errors.Is(err, errNoConnector):
		writeErr(w, http.StatusBadGateway, errorCodeConnectorOffline)
	default:
		writeErr(w, http.StatusInternalServerError, "internal")
	}
}

func headerPairs(header http.Header) [][]string {
	names := make([]string, 0, len(header))
	for name := range header {
		names = append(names, name)
	}
	sort.Strings(names)
	pairs := make([][]string, 0, len(header))
	for _, name := range names {
		for _, val := range header[name] {
			pairs = append(pairs, []string{name, val})
		}
	}
	return pairs
}
