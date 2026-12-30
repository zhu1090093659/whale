package main

import (
	"crypto/x509"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

func TestColdStartStopsAtAdmissionRefusal(t *testing.T) {
	for _, code := range []int{401, 403, 429, 502, 503, 504} {
		t.Run(http.StatusText(code), func(t *testing.T) {
			var first, second atomic.Int32
			primary := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) { first.Add(1); w.WriteHeader(code) }))
			defer primary.Close()
			standby := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				second.Add(1)
				if r.URL.RequestURI() != path || r.Header.Get("Authorization") != "" || r.Header.Get("X-Whale-Hop") != "1" {
					t.Error("wrong upstream request")
					w.WriteHeader(400)
					return
				}
				u := websocket.Upgrader{}
				c, err := u.Upgrade(w, r, nil)
				if err != nil {
					return
				}
				defer c.Close()
				k, b, err := c.ReadMessage()
				if err == nil {
					_ = c.WriteMessage(k, b)
				}
			}))
			defer standby.Close()
			f, err := newFront("wss" + primary.URL[5:] + ",wss" + standby.URL[5:])
			if err != nil {
				t.Fatal(err)
			}
			roots := x509.NewCertPool()
			roots.AddCert(primary.Certificate())
			roots.AddCert(standby.Certificate())
			f.dialer.TLSClientConfig.RootCAs = roots
			e := newEdge(token(), true)
			e.front = f
			server := httptest.NewTLSServer(e)
			defer server.Close()
			roots.AddCert(server.Certificate())
			d := websocket.Dialer{TLSClientConfig: f.dialer.TLSClientConfig.Clone(), HandshakeTimeout: 3 * time.Second}
			url := "wss" + server.URL[5:] + path
			if _, resp, _ := d.Dial(url, http.Header{"Authorization": {"Bearer invalid"}}); resp == nil || resp.StatusCode != 403 || first.Load() != 0 {
				t.Fatal("credentials forwarded")
			}
			c, resp, err := d.Dial(url, nil)
			if code < 500 {
				if err == nil || resp == nil || resp.StatusCode != code || second.Load() != 0 {
					t.Fatal("admission bypassed")
				}
				return
			}
			if err != nil {
				t.Fatal(err)
			}
			defer c.Close()
			if err = c.WriteMessage(websocket.TextMessage, []byte("sealed")); err != nil {
				t.Fatal(err)
			}
			_ = c.SetReadDeadline(time.Now().Add(3 * time.Second))
			if _, b, err := c.ReadMessage(); err != nil || string(b) != "sealed" || first.Load() != 1 || second.Load() != 1 {
				t.Fatal("standby relay failed", err)
			}
		})
	}
}

func TestColdStartRefusesOpenProxy(t *testing.T) {
	for _, v := range []string{"ws://relay.test", "wss://u:p@relay.test", "wss://relay.test/path", "wss://a.dsh-market.com", "wss://relay.test?secret=none", strings.Repeat("wss://a.test,", 4)} {
		if _, err := newFront(v); err == nil {
			t.Error("unsafe upstream allowed")
		}
	}
}
