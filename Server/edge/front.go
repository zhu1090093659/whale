package main

import (
	"crypto/tls"
	"errors"
	"net/http"
	"net/url"
	"strings"
	"sync/atomic"
	"time"

	"github.com/gorilla/websocket"
)

const registerProtocol = "whale.edge.v1"

// Dedicated cold-start ingress for a single host. No destination, credential or forwarding header comes from the phone.
type front struct {
	origins   []string
	dialer    websocket.Dialer
	capacity  chan struct{}
	preferred atomic.Uint32
}

func newFront(raw string) (*front, error) {
	if raw == "" {
		return nil, nil
	}
	f := &front{capacity: make(chan struct{}, 128), dialer: websocket.Dialer{HandshakeTimeout: 1800 * time.Millisecond, TLSClientConfig: &tls.Config{MinVersion: tls.VersionTLS12}}}
	for _, origin := range strings.Split(raw, ",") {
		u, err := url.Parse(origin)
		if err != nil || u.Scheme != "wss" || u.Hostname() == "" || u.User != nil || origin != "wss://"+u.Host || len(f.origins) >= 3 {
			return nil, errors.New("备用中继必须是最多三个独立 WSS 源地址")
		}
		name := strings.ToLower(strings.TrimSuffix(u.Hostname(), "."))
		if strings.HasSuffix(name, ".dsh-market.com") || strings.HasSuffix(name, ".relay.chatwithai.icu") {
			return nil, errors.New("冷启动代理仅供独立自建入口使用")
		}
		f.origins = append(f.origins, origin+path)
	}
	return f, nil
}

func (f *front) serve(w http.ResponseWriter, r *http.Request) {
	if r.Header.Get("Authorization") != "" || r.Header.Get("Cookie") != "" || r.Header.Get("X-Whale-Hop") != "" || r.Header.Get("Sec-WebSocket-Protocol") != "" {
		w.WriteHeader(403)
		return
	}
	select {
	case f.capacity <- struct{}{}:
		defer func() { <-f.capacity }()
	default:
		w.WriteHeader(429)
		return
	}
	start := int(f.preferred.Load())
	for i := range f.origins {
		index := (start + i) % len(f.origins)
		up, resp, err := f.dialer.DialContext(r.Context(), f.origins[index], http.Header{"X-Whale-Hop": {"1"}})
		if err != nil {
			if r.Context().Err() != nil {
				return
			}
			if resp != nil {
				_ = resp.Body.Close()
				// Never buy a second admission decision when the first region refused the user or quota.
				switch resp.StatusCode {
				case 502, 503, 504:
				default:
					w.WriteHeader(resp.StatusCode)
					return
				}
			}
			continue
		}
		defer up.Close()
		upgrade := websocket.Upgrader{HandshakeTimeout: 5 * time.Second}
		down, err := upgrade.Upgrade(w, r, nil)
		if err != nil {
			return
		}
		defer down.Close()
		f.preferred.Store(uint32(index))
		done := make(chan struct{}, 2)
		pipe := func(src, dst *websocket.Conn) {
			defer func() { done <- struct{}{} }()
			src.SetReadLimit(maxFrame)
			for {
				_ = src.SetReadDeadline(time.Now().Add(90 * time.Second))
				kind, body, err := src.ReadMessage()
				if err != nil || kind != websocket.TextMessage {
					var closeErr *websocket.CloseError
					if errors.As(err, &closeErr) && closeErr.Code != 1006 {
						_ = dst.WriteControl(websocket.CloseMessage, websocket.FormatCloseMessage(closeErr.Code, ""), time.Now().Add(time.Second))
					}
					return
				}
				_ = dst.SetWriteDeadline(time.Now().Add(10 * time.Second))
				if dst.WriteMessage(kind, body) != nil {
					return
				}
			}
		}
		go pipe(down, up)
		go pipe(up, down)
		<-done
		_ = up.Close()
		_ = down.Close()
		<-done
		return // Never replay a payload on a new upstream connection.
	}
	w.WriteHeader(502)
}
