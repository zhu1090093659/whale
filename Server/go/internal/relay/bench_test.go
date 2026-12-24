package relay

import (
	"bytes"
	"context"
	"encoding/binary"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/gorilla/websocket"

	"dsh/accountservice/internal/obs"
)

func BenchmarkEncodeChunk(b *testing.B) {
	payload := bytes.Repeat([]byte("x"), 32<<10)
	b.SetBytes(int64(len(payload)))
	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		frame := encodeChunk(chunkWSBinary, 42, payload)
		if len(frame) != 5+len(payload) {
			b.Fatal("unexpected frame len")
		}
	}
}

func BenchmarkNextWriterChunk(b *testing.B) {
	payload := bytes.Repeat([]byte("x"), 32<<10)
	runPair := func(b *testing.B, fn func(sock *connectorSocket) error) {
		upgrader := websocket.Upgrader{
			ReadBufferSize:  64 << 10,
			WriteBufferSize: 64 << 10,
			CheckOrigin:     func(*http.Request) bool { return true },
		}
		done := make(chan struct{})
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			conn, err := upgrader.Upgrade(w, r, nil)
			if err != nil {
				return
			}
			defer func() {
				_ = conn.Close()
				close(done)
			}()
			for {
				_, rdr, err := conn.NextReader()
				if err != nil {
					return
				}
				_, _ = io.Copy(io.Discard, rdr)
			}
		}))
		defer srv.Close()

		dialer := websocket.Dialer{ReadBufferSize: 64 << 10, WriteBufferSize: 64 << 10}
		wsURL := "ws" + strings.TrimPrefix(srv.URL, "http")
		conn, _, err := dialer.Dial(wsURL, nil)
		if err != nil {
			b.Fatalf("dial: %v", err)
		}
		sock := newConnectorSocket(testID, conn)

		b.SetBytes(int64(len(payload)))
		b.ReportAllocs()
		b.ResetTimer()
		for i := 0; i < b.N; i++ {
			if err := fn(sock); err != nil {
				b.Fatalf("send: %v", err)
			}
		}
		b.StopTimer()
		_ = conn.Close()
		<-done
	}

	b.Run("legacy_encodeChunk", func(b *testing.B) {
		runPair(b, func(sock *connectorSocket) error {
			return sock.write(websocket.BinaryMessage, encodeChunk(chunkWSBinary, 42, payload))
		})
	})
	b.Run("zerocopy_NextWriter", func(b *testing.B) {
		runPair(b, func(sock *connectorSocket) error {
			return sock.sendChunk(chunkWSBinary, 42, payload)
		})
	})
}

func BenchmarkBridgeWSForward(b *testing.B) {
	leases, err := OpenLeases(":memory:")
	if err != nil {
		b.Fatalf("OpenLeases: %v", err)
	}
	defer func() { _ = leases.Close() }()
	cfg := &Config{
		DatabasePath: ":memory:",
		Host:         "127.0.0.1",
		PublicSuffix: testSuffix,
		ConnectorURL: "wss://relay.test/__relay/connector",
	}
	app := New(cfg, leases, obs.New(io.Discard, io.Discard))
	if _, err := leases.Claim(context.Background(), testID, sha256Hex(testSecret), cfg.hostnameOf(testID), app.now().Unix(), nil, LeaseQuota{}); err != nil {
		b.Fatalf("Claim: %v", err)
	}
	srv := httptest.NewServer(app)
	defer srv.Close()

	wsBase := "ws" + strings.TrimPrefix(srv.URL, "http")
	connHeader := http.Header{"Authorization": []string{"Bearer " + testSecret}}
	connectorConn, _, err := websocket.DefaultDialer.Dial(wsBase+connectorPath+"?id="+testID, connHeader)
	if err != nil {
		b.Fatalf("dial connector: %v", err)
	}
	defer func() { _ = connectorConn.Close() }()

	connectorStop := make(chan struct{})
	go func() {
		defer close(connectorStop)
		for {
			mt, msg, err := connectorConn.ReadMessage()
			if err != nil {
				return
			}
			if mt == websocket.TextMessage {
				if strings.Contains(string(msg), "\"ws-open\"") {
					_ = connectorConn.WriteJSON(controlFrame{T: "ws-accept", ID: 1})
				}
				continue
			}
			if mt == websocket.BinaryMessage && len(msg) >= 5 {
				kind := msg[0]
				id := binary.BigEndian.Uint32(msg[1:5])
				w, err := connectorConn.NextWriter(websocket.BinaryMessage)
				if err != nil {
					return
				}
				var head [5]byte
				head[0] = kind
				binary.BigEndian.PutUint32(head[1:5], id)
				_, _ = w.Write(head[:])
				_, _ = w.Write(msg[5:])
				_ = w.Close()
			}
		}
	}()

	downHeader := http.Header{"Host": []string{testID + testSuffix}}
	downConn, _, err := websocket.DefaultDialer.Dial(wsBase+downstreamPath, downHeader)
	if err != nil {
		b.Fatalf("dial downstream: %v", err)
	}
	defer func() { _ = downConn.Close() }()

	payload := bytes.Repeat([]byte("a"), 4<<10)
	b.SetBytes(int64(len(payload)))
	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		if err := downConn.WriteMessage(websocket.BinaryMessage, payload); err != nil {
			b.Fatalf("downstream write: %v", err)
		}
		_, echoed, err := downConn.ReadMessage()
		if err != nil {
			b.Fatalf("downstream read: %v", err)
		}
		if len(echoed) != len(payload) {
			b.Fatalf("echo len = %d, want %d", len(echoed), len(payload))
		}
	}
	b.StopTimer()
	_ = downConn.Close()
	_ = connectorConn.Close()
	<-connectorStop
}
