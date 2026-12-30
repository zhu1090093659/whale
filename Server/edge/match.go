package main

import (
	"bufio"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/base64"
	"io"
	"net"
	"net/netip"
	"strings"
	"sync"
	"time"
)

// Only the two tickets on an authenticated host stream can meet. Never accept a caller-supplied destination.
type participant struct {
	m      *meeting
	side   int
	ticket string
}
type meeting struct {
	sync.Mutex
	until    time.Time
	udp      [2]string
	tcp      [2]chan string
	address  [2]string
	attempts [2]int
}

func handle(ticket string) string {
	sum := sha256.Sum256([]byte(ticket))
	return base64.RawURLEncoding.EncodeToString(sum[:])
}

func addressProof(ticket, transport, address string) string {
	mac := hmac.New(sha256.New, []byte(ticket))
	_, _ = io.WriteString(mac, transport+"."+address)
	return "WA1." + base64.RawURLEncoding.EncodeToString(mac.Sum(nil)[:16]) + "." + address
}

func (e *edge) find(ticket string) participant {
	e.mu.RLock()
	p := e.tickets[ticket]
	e.mu.RUnlock()
	if p.m == nil || !time.Now().Before(p.m.until) {
		return participant{}
	}
	return p
}
func (e *edge) allowed(src netip.AddrPort) bool {
	ip := src.Addr().Unmap()
	if !ip.Is4() || src.Port() < 1024 {
		return false
	}
	if e.local {
		return ip.IsLoopback()
	}
	return ip.IsGlobalUnicast() && !ip.IsPrivate() && !netip.MustParsePrefix("100.64.0.0/10").Contains(ip) && ip.As4()[0] < 224
}

func (e *edge) udpRequest(src netip.AddrPort, frame string) string {
	if !e.allowed(src) || len(frame) > 80 {
		return ""
	}
	s := strings.Split(strings.TrimSuffix(frame, "\n"), ".")
	if len(s) < 2 || len(s) > 3 || s[0] != "WM1" {
		return ""
	}
	p := e.find(s[1])
	if p.m == nil {
		return ""
	}
	m, i := p.m, p.side
	m.Lock()
	defer m.Unlock()
	if m.attempts[i] >= 40 {
		return ""
	}
	m.attempts[i]++
	mac := hmac.New(sha256.New, []byte(e.secret))
	_, _ = io.WriteString(mac, s[1]+"/"+src.String())
	cookie := base64.RawURLEncoding.EncodeToString(mac.Sum(nil)[:16])
	if len(s) == 2 {
		return "WC1." + cookie
	}
	if !hmac.Equal([]byte(s[2]), []byte(cookie)) {
		return ""
	}
	if m.udp[i] != "" && m.udp[i] != src.String() {
		return ""
	}
	m.udp[i] = src.String()
	if m.udp[1-i] == "" {
		return ""
	}
	return addressProof(p.ticket, "udp", m.udp[1-i])
}

func (e *edge) observe(c *net.TCPConn) {
	defer c.Close()
	a := c.RemoteAddr().(*net.TCPAddr).AddrPort()
	if !e.allowed(a) {
		return
	}
	_ = c.SetDeadline(time.Now().Add(5 * time.Second))
	line, err := bufio.NewReader(io.LimitReader(c, 52)).ReadString('\n')
	if err != nil || !strings.HasPrefix(line, "WM1.") {
		return
	}
	p := e.find(strings.TrimSuffix(line[4:], "\n"))
	if p.m == nil {
		return
	}
	m, i := p.m, p.side
	ch := make(chan string, 1)
	m.Lock()
	if m.tcp[i] != nil {
		m.Unlock()
		return
	}
	m.tcp[i] = ch
	m.address[i] = a.String()
	if other := m.tcp[1-i]; other != nil {
		other <- a.String()
		ch <- m.address[1-i]
	}
	m.Unlock()
	select {
	case peer := <-ch:
		_, _ = io.WriteString(c, addressProof(p.ticket, "tcp", peer)+"\n")
	case <-time.After(4 * time.Second):
	}
}

func (e *edge) matcher(addr string) (func(), error) {
	t, u, err := listenPair(addr, "4")
	if err != nil {
		return nil, err
	}
	e.matchPort = t.Addr().(*net.TCPAddr).Port
	go func() {
		buf := make([]byte, 81)
		for {
			n, src, err := u.(*net.UDPConn).ReadFromUDPAddrPort(buf)
			if err != nil {
				return
			}
			if res := e.udpRequest(src, string(buf[:n])); res != "" {
				_, _ = u.(*net.UDPConn).WriteToUDPAddrPort([]byte(res), src)
			}
		}
	}()
	go func() {
		limit := make(chan struct{}, 128)
		for {
			c, err := t.(*net.TCPListener).AcceptTCP()
			if err != nil {
				return
			}
			select {
			case limit <- struct{}{}:
				go func() { defer func() { <-limit }(); e.observe(c) }()
			default:
				_ = c.Close()
			}
		}
	}()
	return func() { _ = t.Close(); _ = u.Close() }, nil
}
