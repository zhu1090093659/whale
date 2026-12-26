package relay

import (
	"context"
	"encoding/binary"
	"net"
	"testing"
	"time"
)

func testTx(seed byte) [12]byte {
	var tx [12]byte
	for i := range tx {
		tx[i] = seed + byte(i)
	}
	return tx
}

func readUDP(t *testing.T, c *net.UDPConn, d time.Duration) ([]byte, bool) {
	t.Helper()
	_ = c.SetReadDeadline(time.Now().Add(d))
	buf := make([]byte, 2048)
	n, err := c.Read(buf)
	if err != nil {
		return nil, false
	}
	return buf[:n], true
}

func TestSTUNBindingLoopbackRealUDP(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	srv, err := ListenSTUN(ctx, "127.0.0.1:0", STUNServerConfig{})
	if err != nil {
		t.Fatalf("ListenSTUN: %v", err)
	}
	defer srv.Close()
	c, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.ParseIP("127.0.0.1"), Port: 0})
	if err != nil {
		t.Fatalf("ListenUDP client: %v", err)
	}
	defer c.Close()
	tx := testTx(7)
	if _, err := c.WriteToUDP(BuildSTUNBindingRequest(tx), srv.Addr().(*net.UDPAddr)); err != nil {
		t.Fatal(err)
	}
	resp, ok := readUDP(t, c, 2*time.Second)
	if !ok {
		t.Fatal("no STUN response")
	}
	ap, err := ParseSTUNXORMapped(resp, tx)
	if err != nil {
		t.Fatalf("ParseSTUNXORMapped: %v", err)
	}
	wantPort := c.LocalAddr().(*net.UDPAddr).Port
	if ap.Port() != uint16(wantPort) || !ap.Addr().IsLoopback() {
		t.Fatalf("got mapped %v, want port %d loopback", ap, wantPort)
	}
	if _, err := ParseSTUNXORMapped(resp, testTx(9)); err == nil {
		t.Fatal("mismatched transaction ID accepted")
	}
}

func TestSTUNIPv6XORAndMalformedPackets(t *testing.T) {
	tx := testTx(3)
	addr6 := &net.UDPAddr{IP: net.ParseIP("2001:db8::1234"), Port: 4242}
	xma, ok := encodeXORMappedAddress(addr6, tx)
	if !ok {
		t.Fatal("encode IPv6 failed")
	}
	msg := buildSTUNMessage(STUNTypeBindingSuccess, tx, []stunTLV{{typ: STUNAttrXORMappedAddress, val: xma}}, true)
	ap, err := ParseSTUNXORMapped(msg, tx)
	if err != nil || ap.Port() != 4242 || ap.Addr().String() != "2001:db8::1234" {
		t.Fatalf("IPv6 roundtrip got %v %v", ap, err)
	}

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	srv, err := ListenSTUN(ctx, "127.0.0.1:0", STUNServerConfig{})
	if err != nil {
		t.Fatal(err)
	}
	defer srv.Close()
	c, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.ParseIP("127.0.0.1"), Port: 0})
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	server := srv.Addr().(*net.UDPAddr)

	badMagic := BuildSTUNBindingRequest(tx)
	badMagic[4] = 0
	trailing := append(append([]byte(nil), badMagic[0:0]...), BuildSTUNBindingRequest(tx)...)
	trailing = append(trailing, 0)
	for i, p := range [][]byte{make([]byte, 10), badMagic, trailing} {
		_, _ = c.WriteToUDP(p, server)
		if got, ok := readUDP(t, c, 80*time.Millisecond); ok {
			t.Fatalf("case %d: malformed framing got reply %x", i, got)
		}
	}

	unknownReq := BuildSTUNBindingRequest(tx, STUNAttribute{Type: 0x7777, Value: []byte{1, 2}})
	_, _ = c.WriteToUDP(unknownReq, server)
	resp, ok := readUDP(t, c, 2*time.Second)
	if !ok || binary.BigEndian.Uint16(resp[0:2]) != STUNTypeBindingError {
		t.Fatalf("expected STUN error for unknown required attr, got %x", resp)
	}
	if string(resp[8:20]) != string(tx[:]) {
		t.Fatal("error response lost transaction ID")
	}

	badTLV := BuildSTUNBindingRequest(tx)
	badTLV = append(badTLV, 0, 6, 0, 20, 0, 0, 0, 0)
	binary.BigEndian.PutUint16(badTLV[2:4], 8)
	_, _ = c.WriteToUDP(badTLV, server)
	resp, ok = readUDP(t, c, 2*time.Second)
	if !ok || binary.BigEndian.Uint16(resp[0:2]) != STUNTypeBindingError {
		t.Fatalf("expected 400 for malformed TLV, got %x", resp)
	}
}

func TestSTUNRateLimitAndAuthorizedPunch(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	srv, err := ListenSTUN(ctx, "127.0.0.1:0", STUNServerConfig{PerIPRate: 0.001, PerIPBurst: 2, GlobalRate: 100, GlobalBurst: 100})
	if err != nil {
		t.Fatal(err)
	}
	defer srv.Close()
	c, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.ParseIP("127.0.0.1"), Port: 0})
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	server := srv.Addr().(*net.UDPAddr)
	for i := byte(1); i <= 4; i++ {
		_, _ = c.WriteToUDP(BuildSTUNBindingRequest(testTx(i)), server)
	}
	count := 0
	for {
		resp, ok := readUDP(t, c, 120*time.Millisecond)
		if !ok {
			break
		}
		if _, err := ParseSTUNXORMapped(resp, testTx(byte(count+1))); err != nil {
			t.Fatalf("rate-limited response tx mismatch: %v", err)
		}
		count++
	}
	if count != 2 {
		t.Fatalf("got %d responses, want burst of 2", count)
	}

	srv2, err := ListenSTUN(ctx, "127.0.0.1:0", STUNServerConfig{PerIPRate: 1000, PerIPBurst: 100})
	if err != nil {
		t.Fatal(err)
	}
	defer srv2.Close()
	c2, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.ParseIP("127.0.0.1"), Port: 0})
	if err != nil {
		t.Fatal(err)
	}
	defer c2.Close()
	c, server = c2, srv2.Addr().(*net.UDPAddr)
	_ = srv
	var cookie [32]byte
	for i := range cookie {
		cookie[i] = byte(i + 1)
	}
	if err := srv2.AuthorizePunchAttempt(PunchAttempt{ID: "a1", Cookie: cookie, SourceIP: "127.0.0.1", ExpiresAt: time.Now().Add(5 * time.Second), MaxEchoes: 1}); err != nil {
		t.Fatalf("AuthorizePunchAttempt: %v", err)
	}
	bad := append([]byte(nil), cookie[:]...)
	bad[0] ^= 0xff
	_, _ = c.WriteToUDP(bad, server)
	if _, ok := readUDP(t, c, 80*time.Millisecond); ok {
		t.Fatal("unauthorized cookie echoed")
	}
	_, _ = c.WriteToUDP(cookie[:], server)
	if echo, ok := readUDP(t, c, 2*time.Second); !ok || string(echo) != string(cookie[:]) {
		t.Fatalf("expected cookie echo, got %x ok=%v", echo, ok)
	}
	_, _ = c.WriteToUDP(cookie[:], server)
	if _, ok := readUDP(t, c, 80*time.Millisecond); ok {
		t.Fatal("replayed cookie echoed past MaxEchoes")
	}
	if err := srv2.AuthorizePunchAttempt(PunchAttempt{ID: "long", Cookie: cookie, SourceIP: "127.0.0.1", ExpiresAt: time.Now().Add(2 * time.Minute)}); err == nil {
		t.Fatal("long-lived punch attempt accepted")
	}
}

func TestParseSTUNXORMappedIPv4AndRejectsInvalidResponses(t *testing.T) {
	tx := testTx(21)
	addr4 := &net.UDPAddr{IP: net.IPv4(203, 0, 113, 9), Port: 51820}
	xma4, ok := encodeXORMappedAddress(addr4, tx)
	if !ok {
		t.Fatal("encode IPv4 failed")
	}
	mappedTLV := stunTLV{typ: STUNAttrXORMappedAddress, val: xma4}
	valid := buildSTUNMessage(STUNTypeBindingSuccess, tx, []stunTLV{mappedTLV}, true)
	ap, err := ParseSTUNXORMapped(valid, tx)
	if err != nil || !ap.Addr().Is4() || ap.Addr().String() != "203.0.113.9" || ap.Port() != 51820 {
		t.Fatalf("IPv4 roundtrip got %v %v", ap, err)
	}

	badCookie := append([]byte(nil), valid...)
	badCookie[4] ^= 0xff
	badCRC := append([]byte(nil), valid...)
	badCRC[len(badCRC)-1] ^= 0xff
	afterFP := append(append([]byte(nil), valid...), 0x77, 0x77, 0, 0)
	binary.BigEndian.PutUint16(afterFP[2:4], uint16(len(afterFP)-STUNHeaderSize))

	badFamily := append([]byte(nil), xma4...)
	badFamily[1] = 3
	nonZeroReserved := append([]byte(nil), xma4...)
	nonZeroReserved[0] = 1

	truncatedTLV := append([]byte(nil), valid[:STUNHeaderSize]...)
	truncatedTLV = append(truncatedTLV, 0x00, 0x20, 0x00, 0x08, 0x00, 0x00, 0x00, 0x00)
	binary.BigEndian.PutUint16(truncatedTLV[2:4], uint16(len(truncatedTLV)-STUNHeaderSize))

	cases := map[string][]byte{
		"too short":               valid[:STUNHeaderSize-1],
		"bad cookie":              badCookie,
		"trailing bytes":          append(append([]byte(nil), valid...), 0),
		"missing fingerprint":     buildSTUNMessage(STUNTypeBindingSuccess, tx, []stunTLV{mappedTLV}, false),
		"fingerprint crc":         badCRC,
		"attribute after fp":      afterFP,
		"request type":            buildSTUNMessage(STUNTypeBindingRequest, tx, []stunTLV{mappedTLV}, true),
		"error response type":     buildSTUNMessage(STUNTypeBindingError, tx, []stunTLV{mappedTLV}, true),
		"nonzero mapped reserved": buildSTUNMessage(STUNTypeBindingSuccess, tx, []stunTLV{{typ: STUNAttrXORMappedAddress, val: nonZeroReserved}}, true),
		"unsupported family":      buildSTUNMessage(STUNTypeBindingSuccess, tx, []stunTLV{{typ: STUNAttrXORMappedAddress, val: badFamily}}, true),
		"short ipv4 value":        buildSTUNMessage(STUNTypeBindingSuccess, tx, []stunTLV{{typ: STUNAttrXORMappedAddress, val: xma4[:7]}}, true),
		"truncated attribute":     truncatedTLV,
	}
	for name, msg := range cases {
		if _, err := ParseSTUNXORMapped(msg, tx); err == nil {
			t.Errorf("%s: expected parse error", name)
		}
	}
	if _, err := ParseSTUNXORMapped(valid, testTx(99)); err == nil {
		t.Fatal("mismatched transaction ID accepted")
	}
}

func TestValidSTUNFramingAndXORParse(t *testing.T) {
	tx := testTx(42)
	addr4 := &net.UDPAddr{IP: net.IPv4(198, 51, 100, 23), Port: 3478}
	xma4, ok := encodeXORMappedAddress(addr4, tx)
	if !ok {
		t.Fatal("encode IPv4 failed")
	}
	attrs := []stunTLV{{typ: STUNAttrXORMappedAddress, val: xma4}}
	success := buildSTUNMessage(STUNTypeBindingSuccess, tx, attrs, true)

	msgType, attrLen, gotTx, ok := validSTUNFraming(success, stunMaxDatagramSize)
	if !ok || msgType != STUNTypeBindingSuccess || int(attrLen)+STUNHeaderSize != len(success) || gotTx != tx {
		t.Fatalf("validSTUNFraming rejected Binding Success: type=0x%04x ok=%v", msgType, ok)
	}
	ap, err := ParseSTUNXORMapped(success, tx)
	if err != nil || ap.Port() != 3478 || ap.Addr().String() != "198.51.100.23" {
		t.Fatalf("ParseSTUNXORMapped IPv4 success = %v, %v", ap, err)
	}

	badLen := append([]byte(nil), success...)
	binary.BigEndian.PutUint16(badLen[2:4], uint16(len(success)-STUNHeaderSize+4))
	if _, _, _, ok := validSTUNFraming(badLen, 0); ok {
		t.Fatal("validSTUNFraming accepted header length mismatch")
	}
	if _, _, _, ok := validSTUNFraming(success, len(success)-1); ok {
		t.Fatal("validSTUNFraming accepted packet above maxSize")
	}
	indication := buildSTUNMessage(0x0011, tx, attrs, true)
	if _, _, _, ok := validSTUNFraming(indication, 0); ok {
		t.Fatal("validSTUNFraming accepted non-Binding message type")
	}
	if _, err := ParseSTUNXORMapped(badLen, tx); err == nil {
		t.Fatal("ParseSTUNXORMapped accepted header length mismatch")
	}
}

func TestSTUNBindingResponseWithPunchCookieAttribute(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	srv, err := ListenSTUN(ctx, "127.0.0.1:0", STUNServerConfig{})
	if err != nil {
		t.Fatalf("ListenSTUN: %v", err)
	}
	defer srv.Close()
	c, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.ParseIP("127.0.0.1"), Port: 0})
	if err != nil {
		t.Fatalf("ListenUDP client: %v", err)
	}
	defer c.Close()

	var cookie [32]byte
	for i := range cookie {
		cookie[i] = byte(i + 1)
	}
	if err := srv.AuthorizePunchAttempt(PunchAttempt{ID: "parse-cookie", Cookie: cookie, SourceIP: "127.0.0.1", ExpiresAt: time.Now().Add(10 * time.Second), MaxEchoes: 1}); err != nil {
		t.Fatalf("AuthorizePunchAttempt: %v", err)
	}
	tx := testTx(77)
	req := BuildSTUNBindingRequest(tx, STUNAttribute{Type: STUNAttrPunchCookie, Value: cookie[:]})
	if _, err := c.WriteToUDP(req, srv.Addr().(*net.UDPAddr)); err != nil {
		t.Fatal(err)
	}
	resp, ok := readUDP(t, c, 2*time.Second)
	if !ok {
		t.Fatal("no STUN response")
	}
	ap, err := ParseSTUNXORMapped(resp, tx)
	if err != nil {
		t.Fatalf("ParseSTUNXORMapped: %v", err)
	}
	wantPort := c.LocalAddr().(*net.UDPAddr).Port
	if ap.Port() != uint16(wantPort) || ap.Addr().String() != "127.0.0.1" {
		t.Fatalf("got mapped %v, want 127.0.0.1:%d", ap, wantPort)
	}
}
