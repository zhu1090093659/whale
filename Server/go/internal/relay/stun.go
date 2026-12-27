package relay

import (
	"context"
	"crypto/subtle"
	"encoding/binary"
	"errors"
	"fmt"
	"hash/crc32"
	"net"
	"net/netip"
	"sync"
	"sync/atomic"
	"time"
)

const (
	STUNHeaderSize           = 20
	STUNMagicCookie          = 0x2112A442
	STUNTypeBindingRequest   = 0x0001
	STUNTypeBindingSuccess   = 0x0101
	STUNTypeBindingError     = 0x0111
	STUNAttrMappedAddress    = 0x0001
	STUNAttrErrorCode        = 0x0009
	STUNAttrUnknownAttrs     = 0x000A
	STUNAttrXORMappedAddress = 0x0020
	STUNAttrFingerprint      = 0x8028
	STUNAttrPunchCookie      = 0xC001
	stunFingerprintXOR       = 0x5354554E
	MaxPunchAttemptTTL       = 30 * time.Second
	maxPunchAttempts         = 1024
	maxSTUNSourceBuckets     = 4096
	stunMaxDatagramSize      = 1200
)

type STUNAttribute struct {
	Type  uint16
	Value []byte
}

type STUNServerConfig struct {
	MaxPacketSize int
	PerIPRate     float64
	PerIPBurst    int
	GlobalRate    float64
	GlobalBurst   int
}

type tokenBucket struct {
	rate   float64
	burst  float64
	tokens float64
	last   time.Time
}

func (b *tokenBucket) allow(now time.Time) bool {
	if b.last.IsZero() {
		b.tokens = b.burst
	} else if now.After(b.last) {
		b.tokens += now.Sub(b.last).Seconds() * b.rate
		if b.tokens > b.burst {
			b.tokens = b.burst
		}
	}
	b.last = now
	if b.tokens < 1 {
		return false
	}
	b.tokens--
	return true
}

func (b *tokenBucket) idleSince() time.Time { return b.last }

type punchEntry struct {
	id         string
	cookie     [32]byte
	sourceIP   net.IP
	sourcePort int
	expiresAt  time.Time
	remaining  int
}

type PunchAttempt struct {
	ID         string
	Cookie     [32]byte
	SourceIP   string
	SourcePort int
	ExpiresAt  time.Time
	MaxEchoes  int
}

type STUNStats struct {
	Received           uint64
	BindingSuccess     uint64
	BindingError       uint64
	DroppedMalformed   uint64
	DroppedRateLimited uint64
	PunchEchoes        uint64
}

type STUNServer struct {
	cfg         STUNServerConfig
	mu          sync.Mutex
	now         func() time.Time
	buckets     map[string]*tokenBucket
	global      tokenBucket
	attempts    map[string]*punchEntry
	ownedConn   *net.UDPConn
	done        chan struct{}
	closeOnce   sync.Once
	received    atomic.Uint64
	success     atomic.Uint64
	respErr     atomic.Uint64
	malformed   atomic.Uint64
	rateLimited atomic.Uint64
	punchEchoes atomic.Uint64
}

func NewSTUNServer(cfg STUNServerConfig) *STUNServer {
	if cfg.MaxPacketSize <= 0 || cfg.MaxPacketSize > 65507 {
		cfg.MaxPacketSize = stunMaxDatagramSize
	}
	if cfg.PerIPRate <= 0 {
		cfg.PerIPRate = 30
	}
	if cfg.PerIPBurst <= 0 {
		cfg.PerIPBurst = 60
	}
	if cfg.GlobalRate <= 0 {
		cfg.GlobalRate = 2000
	}
	if cfg.GlobalBurst <= 0 {
		cfg.GlobalBurst = 4000
	}
	return &STUNServer{
		cfg:      cfg,
		now:      time.Now,
		buckets:  map[string]*tokenBucket{},
		global:   tokenBucket{rate: cfg.GlobalRate, burst: float64(cfg.GlobalBurst)},
		attempts: map[string]*punchEntry{},
	}
}

func ListenSTUN(ctx context.Context, addr string, cfg STUNServerConfig) (*STUNServer, error) {
	ua, err := net.ResolveUDPAddr("udp", addr)
	if err != nil {
		return nil, err
	}
	conn, err := net.ListenUDP("udp", ua)
	if err != nil {
		return nil, err
	}
	s := NewSTUNServer(cfg)
	s.ownedConn = conn
	s.done = make(chan struct{})
	go func() {
		defer close(s.done)
		_ = s.Serve(ctx, conn)
		_ = conn.Close()
	}()
	return s, nil
}

func (s *STUNServer) Addr() net.Addr {
	if s.ownedConn == nil {
		return nil
	}
	return s.ownedConn.LocalAddr()
}

func (s *STUNServer) Close() error {
	var err error
	s.closeOnce.Do(func() {
		if s.ownedConn != nil {
			err = s.ownedConn.Close()
		}
	})
	if s.done != nil {
		<-s.done
	}
	return err
}

func (s *STUNServer) Stats() STUNStats {
	return STUNStats{
		Received: s.received.Load(), BindingSuccess: s.success.Load(), BindingError: s.respErr.Load(),
		DroppedMalformed: s.malformed.Load(), DroppedRateLimited: s.rateLimited.Load(), PunchEchoes: s.punchEchoes.Load(),
	}
}

func (s *STUNServer) Serve(ctx context.Context, conn *net.UDPConn) error {
	buf := make([]byte, 65536)
	for {
		_ = conn.SetReadDeadline(time.Now().Add(200 * time.Millisecond))
		n, addr, destination, err := readSTUNPacket(conn, buf)
		if ctx.Err() != nil {
			return nil
		}
		if err != nil {
			if errors.Is(err, net.ErrClosed) {
				return nil
			}
			var ne net.Error
			if errors.As(err, &ne) && ne.Timeout() {
				continue
			}
			return err
		}
		if addr == nil {
			continue
		}
		s.received.Add(1)
		if !s.allowPacket(addr.IP.String()) {
			s.rateLimited.Add(1)
			continue
		}
		pkt := buf[:n]
		if resp := s.buildBindingResponse(pkt, addr); resp != nil {
			if err := writeSTUNPacket(conn, resp, addr, destination); err == nil {
				if binary.BigEndian.Uint16(resp[0:2]) == STUNTypeBindingSuccess {
					s.success.Add(1)
				} else {
					s.respErr.Add(1)
				}
			}
			continue
		}
		if len(pkt) == 32 && s.consumePunch(pkt, addr) {
			if err := writeSTUNPacket(conn, pkt, addr, destination); err == nil {
				s.punchEchoes.Add(1)
			}
		}
	}
}

func (s *STUNServer) allowPacket(ip string) bool {
	now := s.now()
	s.mu.Lock()
	defer s.mu.Unlock()
	if !s.global.allow(now) {
		return false
	}
	b := s.buckets[ip]
	if b == nil {
		if len(s.buckets) >= maxSTUNSourceBuckets {
			for k, old := range s.buckets {
				if now.Sub(old.idleSince()) > 2*time.Minute {
					delete(s.buckets, k)
				}
			}
			if len(s.buckets) >= maxSTUNSourceBuckets {
				return false
			}
		}
		b = &tokenBucket{rate: s.cfg.PerIPRate, burst: float64(s.cfg.PerIPBurst)}
		s.buckets[ip] = b
	}
	return b.allow(now)
}

func (s *STUNServer) AuthorizePunchAttempt(a PunchAttempt) error {
	if a.ID == "" || len(a.ID) > 64 {
		return errors.New("punch attempt ID must be 1..64 characters")
	}
	zero := true
	for _, b := range a.Cookie {
		if b != 0 {
			zero = false
			break
		}
	}
	if zero {
		return errors.New("punch cookie must not be all zero")
	}
	ip := net.ParseIP(a.SourceIP)
	if ip == nil || a.SourcePort < 0 || a.SourcePort > 65535 {
		return errors.New("punch attempt requires a valid SourceIP and optional SourcePort")
	}
	now := s.now()
	if !a.ExpiresAt.After(now) || a.ExpiresAt.After(now.Add(MaxPunchAttemptTTL)) {
		return errors.New("punch attempt expiry must be within 30 seconds and in the future")
	}
	if a.MaxEchoes < 0 || a.MaxEchoes > 32 {
		return errors.New("punch MaxEchoes must be between 0 and 32")
	}
	if a.MaxEchoes == 0 {
		a.MaxEchoes = 4
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	for id, old := range s.attempts {
		if !old.expiresAt.After(now) {
			delete(s.attempts, id)
		}
	}
	if _, exists := s.attempts[a.ID]; !exists && len(s.attempts) >= maxPunchAttempts {
		return errors.New("punch attempt capacity reached")
	}
	for id, old := range s.attempts {
		if id != a.ID && subtle.ConstantTimeCompare(old.cookie[:], a.Cookie[:]) == 1 {
			return errors.New("punch cookie is already registered to another attempt")
		}
	}
	cp := a.Cookie
	s.attempts[a.ID] = &punchEntry{id: a.ID, cookie: cp, sourceIP: ip, sourcePort: a.SourcePort, expiresAt: a.ExpiresAt, remaining: a.MaxEchoes}
	return nil
}

func (s *STUNServer) RevokePunchAttempt(id string) {
	s.mu.Lock()
	delete(s.attempts, id)
	s.mu.Unlock()
}

func (s *STUNServer) consumePunch(pkt []byte, addr *net.UDPAddr) bool {
	var cookie [32]byte
	copy(cookie[:], pkt)
	now := s.now()
	s.mu.Lock()
	defer s.mu.Unlock()
	for id, e := range s.attempts {
		if !e.expiresAt.After(now) {
			delete(s.attempts, id)
			continue
		}
		if subtle.ConstantTimeCompare(e.cookie[:], cookie[:]) != 1 {
			continue
		}
		if !e.sourceIP.Equal(addr.IP) || (e.sourcePort != 0 && e.sourcePort != addr.Port) || e.remaining <= 0 {
			continue
		}
		e.remaining--
		if e.remaining == 0 {
			delete(s.attempts, id)
		}
		return true
	}
	return false
}

type stunTLV struct {
	typ      uint16
	val      []byte
	offstart int
}

func BuildSTUNBindingRequest(tx [12]byte, attrs ...STUNAttribute) []byte {
	return buildSTUNMessage(STUNTypeBindingRequest, tx, toTLVs(attrs), false)
}

func toTLVs(attrs []STUNAttribute) []stunTLV {
	out := make([]stunTLV, len(attrs))
	for i, a := range attrs {
		out[i] = stunTLV{typ: a.Type, val: a.Value}
	}
	return out
}

func buildSTUNMessage(msgType uint16, tx [12]byte, attrs []stunTLV, fingerprint bool) []byte {
	total := 0
	for _, a := range attrs {
		total += 4 + (len(a.val)+3)&^3
	}
	if fingerprint {
		total += 8
	}
	buf := make([]byte, STUNHeaderSize+total)
	binary.BigEndian.PutUint16(buf[0:2], msgType)
	binary.BigEndian.PutUint16(buf[2:4], uint16(total))
	binary.BigEndian.PutUint32(buf[4:8], STUNMagicCookie)
	copy(buf[8:20], tx[:])
	off := STUNHeaderSize
	for _, a := range attrs {
		binary.BigEndian.PutUint16(buf[off:off+2], a.typ)
		binary.BigEndian.PutUint16(buf[off+2:off+4], uint16(len(a.val)))
		copy(buf[off+4:], a.val)
		off += 4 + (len(a.val)+3)&^3
	}
	if fingerprint {
		binary.BigEndian.PutUint16(buf[off:off+2], STUNAttrFingerprint)
		binary.BigEndian.PutUint16(buf[off+2:off+4], 4)
		crc := crc32.ChecksumIEEE(buf[:off]) ^ stunFingerprintXOR
		binary.BigEndian.PutUint32(buf[off+4:off+8], crc)
	}
	return buf
}

func validSTUNFraming(pkt []byte, maxSize int) (uint16, uint16, [12]byte, bool) {
	var tx [12]byte
	if len(pkt) < STUNHeaderSize || pkt[0]&0xC0 != 0 || binary.BigEndian.Uint32(pkt[4:8]) != STUNMagicCookie {
		return 0, 0, tx, false
	}
	l := binary.BigEndian.Uint16(pkt[2:4])
	if l%4 != 0 || int(l)+STUNHeaderSize != len(pkt) || (maxSize > 0 && len(pkt) > maxSize) {
		return 0, 0, tx, false
	}
	msgType := binary.BigEndian.Uint16(pkt[0:2])
	if msgType != STUNTypeBindingRequest && msgType != STUNTypeBindingSuccess && msgType != STUNTypeBindingError {
		return 0, 0, tx, false
	}
	copy(tx[:], pkt[8:20])
	return msgType, l, tx, true
}

func (s *STUNServer) buildBindingResponse(pkt []byte, addr *net.UDPAddr) []byte {
	if len(pkt) < STUNHeaderSize || pkt[0]&0xC0 != 0 || binary.BigEndian.Uint32(pkt[4:8]) != STUNMagicCookie {
		return nil
	}
	decl := binary.BigEndian.Uint16(pkt[2:4])
	if decl%4 != 0 || int(decl)+STUNHeaderSize != len(pkt) || len(pkt) > s.cfg.MaxPacketSize {
		s.malformed.Add(1)
		return nil
	}
	if binary.BigEndian.Uint16(pkt[0:2]) != STUNTypeBindingRequest {
		return nil
	}
	var tx [12]byte
	copy(tx[:], pkt[8:20])
	attrs := make([]stunTLV, 0, 4)
	unknown := make([]uint16, 0)
	var fpIndex = -1
	var cookieAttr *stunTLV
	for off := STUNHeaderSize; off < len(pkt); {
		if off+4 > len(pkt) {
			return s.buildError(tx, 400, "Bad Request", nil)
		}
		typ := binary.BigEndian.Uint16(pkt[off : off+2])
		l := int(binary.BigEndian.Uint16(pkt[off+2 : off+4]))
		end := off + 4 + (l+3)&^3
		if end > len(pkt) {
			return s.buildError(tx, 400, "Bad Request", nil)
		}
		attrs = append(attrs, stunTLV{typ: typ, val: pkt[off+4 : off+4+l], offstart: off})
		if typ == STUNAttrFingerprint {
			if fpIndex != -1 {
				return s.buildError(tx, 400, "Bad Request", nil)
			}
			fpIndex = len(attrs) - 1
		}
		if typ == STUNAttrPunchCookie {
			v := append([]byte(nil), pkt[off+4:off+4+l]...)
			cookieAttr = &stunTLV{typ: typ, val: v}
		}
		if typ < 0x8000 {
			unknown = append(unknown, typ)
		}
		off = end
	}
	if fpIndex != -1 {
		fa := attrs[fpIndex]
		if fpIndex != len(attrs)-1 || len(fa.val) != 4 {
			return s.buildError(tx, 400, "Bad Request", nil)
		}
		want := crc32.ChecksumIEEE(pkt[:fa.offstart]) ^ stunFingerprintXOR
		got := binary.BigEndian.Uint32(fa.val)
		if got != want {
			return s.buildError(tx, 400, "Bad Request", nil)
		}
	}
	if len(unknown) > 0 {
		if len(unknown) > 16 {
			unknown = unknown[:16]
		}
		uv := make([]byte, 2*len(unknown))
		for i, u := range unknown {
			binary.BigEndian.PutUint16(uv[2*i:], u)
		}
		return s.buildError(tx, 420, "Unknown Attribute", []stunTLV{{typ: STUNAttrUnknownAttrs, val: uv}})
	}
	xma, ok := encodeXORMappedAddress(addr, tx)
	if !ok {
		return nil
	}
	out := []stunTLV{{typ: STUNAttrXORMappedAddress, val: xma}}
	if cookieAttr != nil && len(cookieAttr.val) == 32 && s.consumePunch(cookieAttr.val, addr) {
		out = append(out, *cookieAttr)
		s.punchEchoes.Add(1)
	}
	return buildSTUNMessage(STUNTypeBindingSuccess, tx, out, true)
}

func (s *STUNServer) buildError(tx [12]byte, code int, reason string, extra []stunTLV) []byte {
	v := make([]byte, 4+len(reason))
	v[2] = byte(code / 100)
	v[3] = byte(code % 100)
	copy(v[4:], reason)
	attrs := make([]stunTLV, 0, 1+len(extra))
	attrs = append(attrs, stunTLV{typ: STUNAttrErrorCode, val: v})
	attrs = append(attrs, extra...)
	return buildSTUNMessage(STUNTypeBindingError, tx, attrs, true)
}

func encodeXORMappedAddress(addr *net.UDPAddr, tx [12]byte) ([]byte, bool) {
	if addr == nil || addr.Port < 0 || addr.Port > 65535 {
		return nil, false
	}
	ip4 := addr.IP.To4()
	if ip4 != nil {
		v := make([]byte, 8)
		v[1] = 1
		binary.BigEndian.PutUint16(v[2:4], uint16(addr.Port)^uint16(STUNMagicCookie>>16))
		binary.BigEndian.PutUint32(v[4:8], binary.BigEndian.Uint32(ip4)^STUNMagicCookie)
		return v, true
	}
	ip16 := addr.IP.To16()
	if ip16 == nil {
		return nil, false
	}
	v := make([]byte, 20)
	v[1] = 2
	binary.BigEndian.PutUint16(v[2:4], uint16(addr.Port)^uint16(STUNMagicCookie>>16))
	var mask [16]byte
	binary.BigEndian.PutUint32(mask[0:4], STUNMagicCookie)
	copy(mask[4:16], tx[:])
	for i := 0; i < 16; i++ {
		v[4+i] = ip16[i] ^ mask[i]
	}
	return v, true
}

func ParseSTUNXORMapped(msg []byte, expectedTx [12]byte) (netip.AddrPort, error) {
	_, _, tx, ok := validSTUNFraming(msg, 65507)
	if !ok {
		return netip.AddrPort{}, errors.New("invalid STUN framing")
	}
	if subtle.ConstantTimeCompare(tx[:], expectedTx[:]) != 1 {
		return netip.AddrPort{}, errors.New("transaction ID mismatch")
	}
	if binary.BigEndian.Uint16(msg[0:2]) != STUNTypeBindingSuccess {
		return netip.AddrPort{}, fmt.Errorf("not a Binding success response: 0x%04x", binary.BigEndian.Uint16(msg[0:2]))
	}
	fpSeen := false
	var mapped []byte
	for off := STUNHeaderSize; off < len(msg); {
		typ := binary.BigEndian.Uint16(msg[off : off+2])
		l := int(binary.BigEndian.Uint16(msg[off+2 : off+4]))
		end := off + 4 + (l+3)&^3
		if end > len(msg) {
			return netip.AddrPort{}, errors.New("truncated STUN attribute")
		}
		if fpSeen {
			return netip.AddrPort{}, errors.New("attribute after FINGERPRINT")
		}
		if typ == STUNAttrFingerprint {
			if l != 4 || end != len(msg) {
				return netip.AddrPort{}, errors.New("invalid FINGERPRINT placement or length")
			}
			if binary.BigEndian.Uint32(msg[off+4:end]) != crc32.ChecksumIEEE(msg[:off])^stunFingerprintXOR {
				return netip.AddrPort{}, errors.New("FINGERPRINT mismatch")
			}
			fpSeen = true
		}
		if typ == STUNAttrXORMappedAddress && mapped == nil {
			mapped = msg[off+4 : off+4+l]
		}
		off = end
	}
	if !fpSeen || len(mapped) < 4 || mapped[0] != 0 {
		return netip.AddrPort{}, errors.New("missing XOR-MAPPED-ADDRESS or FINGERPRINT")
	}
	xport := binary.BigEndian.Uint16(mapped[2:4]) ^ uint16(STUNMagicCookie>>16)
	switch mapped[1] {
	case 1:
		if len(mapped) != 8 {
			return netip.AddrPort{}, errors.New("invalid IPv4 XOR-MAPPED-ADDRESS length")
		}
		var raw [4]byte
		for i := 0; i < 4; i++ {
			raw[i] = mapped[4+i] ^ byte(uint32(STUNMagicCookie)>>uint(24-8*i))
		}
		return netip.AddrPortFrom(netip.AddrFrom4(raw), xport), nil
	case 2:
		if len(mapped) != 20 {
			return netip.AddrPort{}, errors.New("invalid IPv6 XOR-MAPPED-ADDRESS length")
		}
		var mask [16]byte
		binary.BigEndian.PutUint32(mask[0:4], STUNMagicCookie)
		copy(mask[4:], expectedTx[:])
		var raw [16]byte
		for i := 0; i < 16; i++ {
			raw[i] = mapped[4+i] ^ mask[i]
		}
		return netip.AddrPortFrom(netip.AddrFrom16(raw), xport), nil
	}
	return netip.AddrPort{}, errors.New("unsupported XOR-MAPPED-ADDRESS family")
}
