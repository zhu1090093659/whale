package relay

import (
	"bytes"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"math/big"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	"dsh/accountservice/internal/netutil"
)

const (
	rendezvousBundlePrefix            = "/rendezvous/v1/bundles/"
	maxRendezvousBodyBytes            = 32 * 1024
	maxRendezvousCandidates           = 32
	maxRendezvousWindowMs       int64 = 120_000
	rendezvousSkewMs            int64 = 30_000
	rendezvousReadTokenTTLMs          = int64((24 * time.Hour) / time.Millisecond)
	defaultRendezvousMaxEntries       = 1024
	maxRendezvousNoncesPerHost        = 256
	capabilityP2PV1                   = "transport.p2p.v1"
)

const rendezvousSigningPrefix = "WhaleTransportBundleV1\n"

var (
	hostIdentityPattern = regexp.MustCompile(`^[A-Za-z0-9_-]{43}$`)
	candidateIDPattern  = regexp.MustCompile(`^[A-Za-z0-9_-]{1,64}$`)
	readTokenPattern    = regexp.MustCompile(`^[A-Za-z0-9_-]{32,86}$`)
	dnsLabelPattern     = regexp.MustCompile(`^[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?$`)
)

var lanPrefixes = []netip.Prefix{
	netip.MustParsePrefix("10.0.0.0/8"),
	netip.MustParsePrefix("172.16.0.0/12"),
	netip.MustParsePrefix("192.168.0.0/16"),
	netip.MustParsePrefix("169.254.0.0/16"),
	netip.MustParsePrefix("fc00::/7"),
	netip.MustParsePrefix("fe80::/10"),
}

type rendezvousError struct {
	status     int
	code       string
	retryAfter time.Duration
}

func (e *rendezvousError) Error() string { return e.code }

func rvErr(status int, code string) *rendezvousError {
	return &rendezvousError{status: status, code: code}
}

var errDuplicateJSONKey = errors.New("duplicate JSON object key")

const maxRendezvousJSONDepth = 64

func decodeJSONNoDup(raw []byte) (map[string]any, error) {
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.UseNumber()
	v, err := decodeJSONValue(dec, 0)
	if err != nil {
		return nil, err
	}
	obj, ok := v.(map[string]any)
	if !ok {
		return nil, errors.New("expected JSON object")
	}
	if _, err = dec.Token(); !errors.Is(err, io.EOF) {
		return nil, errors.New("trailing data after JSON object")
	}
	return obj, nil
}

func decodeJSONValue(dec *json.Decoder, depth int) (any, error) {
	if depth > maxRendezvousJSONDepth {
		return nil, errors.New("json nesting too deep")
	}
	tok, err := dec.Token()
	if err != nil {
		return nil, err
	}
	delim, isDelim := tok.(json.Delim)
	if !isDelim {
		return tok, nil
	}
	switch delim {
	case '{':
		obj := map[string]any{}
		for dec.More() {
			kt, err := dec.Token()
			if err != nil {
				return nil, err
			}
			key, ok := kt.(string)
			if !ok {
				return nil, errors.New("object key must be string")
			}
			if _, dup := obj[key]; dup {
				return nil, errDuplicateJSONKey
			}
			val, err := decodeJSONValue(dec, depth+1)
			if err != nil {
				return nil, err
			}
			obj[key] = val
		}
		if end, err := dec.Token(); err != nil || end != json.Delim('}') {
			return nil, errors.New("unterminated JSON object")
		}
		return obj, nil
	case '[':
		arr := []any{}
		for dec.More() {
			val, err := decodeJSONValue(dec, depth+1)
			if err != nil {
				return nil, err
			}
			arr = append(arr, val)
		}
		if end, err := dec.Token(); err != nil || end != json.Delim(']') {
			return nil, errors.New("unterminated JSON array")
		}
		return arr, nil
	default:
		return nil, errors.New("unexpected JSON delimiter")
	}
}

func decodeStrictB64URL(s string) ([]byte, error) {
	b, err := base64.RawURLEncoding.Strict().DecodeString(s)
	if err != nil || base64.RawURLEncoding.EncodeToString(b) != s {
		return nil, errors.New("non-canonical base64url")
	}
	return b, nil
}

func rvInt(m map[string]any, key string) (int64, bool) {
	n, ok := m[key].(json.Number)
	if !ok {
		return 0, false
	}
	v, err := n.Int64()
	if err != nil {
		return 0, false
	}
	return v, true
}

func rvString(m map[string]any, key string) (string, bool) {
	s, ok := m[key].(string)
	return s, ok
}

type verifiedBundle struct {
	raw          []byte
	unsignedJCS  []byte
	contentHash  [32]byte
	catalogHash  [32]byte
	hostIdentity string
	bootID       string
	nonce        string
	generation   int64
	issuedAt     int64
	expiresAt    int64
	candidateCnt int
}

func parseAndVerifyBundle(raw []byte, pathHostIdentity string, nowMs int64) (*verifiedBundle, *rendezvousError) {
	bad := func() (*verifiedBundle, *rendezvousError) { return nil, rvErr(http.StatusBadRequest, "invalid-bundle") }
	if !utf8.Valid(raw) {
		return bad()
	}
	obj, err := decodeJSONNoDup(raw)
	if err != nil {
		return bad()
	}
	if v, ok := rvInt(obj, "version"); !ok || v != 1 {
		return bad()
	}
	hostIdentity, ok := rvString(obj, "hostIdentity")
	if !ok || !hostIdentityPattern.MatchString(hostIdentity) || hostIdentity != pathHostIdentity {
		return bad()
	}
	spkiB64, ok := rvString(obj, "hostPublicKey")
	if !ok {
		return bad()
	}
	spkiDER, err := decodeStrictB64URL(spkiB64)
	if err != nil {
		return bad()
	}
	parsedKey, err := x509.ParsePKIXPublicKey(spkiDER)
	if err != nil {
		return bad()
	}
	pub, ok := parsedKey.(*ecdsa.PublicKey)
	if !ok || pub.Curve != elliptic.P256() {
		return bad()
	}
	spkiHash := sha256.Sum256(spkiDER)
	if base64.RawURLEncoding.EncodeToString(spkiHash[:]) != hostIdentity {
		return bad()
	}

	sigB64, ok := rvString(obj, "sig")
	if !ok {
		return nil, rvErr(http.StatusForbidden, "bad-signature")
	}
	sigBytes, err := decodeStrictB64URL(sigB64)
	if err != nil || len(sigBytes) != 64 {
		return nil, rvErr(http.StatusForbidden, "bad-signature")
	}
	unsigned := make(map[string]any, len(obj))
	for k, v := range obj {
		if k != "sig" {
			unsigned[k] = v
		}
	}
	jcsBytes, err := jcsMarshal(unsigned)
	if err != nil {
		return bad()
	}
	digest := sha256.Sum256(append([]byte(rendezvousSigningPrefix), jcsBytes...))
	r := new(big.Int).SetBytes(sigBytes[:32])
	s := new(big.Int).SetBytes(sigBytes[32:])
	if !ecdsa.Verify(pub, digest[:], r, s) {
		return nil, rvErr(http.StatusForbidden, "bad-signature")
	}

	// issuedAt, expiresAt and nonce rotate per renewal; sig is already absent from unsigned.
	catalogFields := make(map[string]any, len(unsigned))
	for k, v := range unsigned {
		if k != "issuedAt" && k != "expiresAt" && k != "nonce" {
			catalogFields[k] = v
		}
	}
	catalogJCS, err := jcsMarshal(catalogFields)
	if err != nil {
		return bad()
	}

	bootID, ok := rvString(obj, "bootId")
	if !ok {
		return bad()
	}
	bootBytes, err := decodeStrictB64URL(bootID)
	if err != nil || len(bootBytes) != 16 {
		return bad()
	}
	nonce, ok := rvString(obj, "nonce")
	if !ok {
		return bad()
	}
	nonceBytes, err := decodeStrictB64URL(nonce)
	if err != nil || len(nonceBytes) != 16 {
		return bad()
	}
	generation, ok := rvInt(obj, "generation")
	if !ok || generation < 1 || generation > maxJCSSafeInteger {
		return bad()
	}
	issuedAt, okI := rvInt(obj, "issuedAt")
	expiresAt, okE := rvInt(obj, "expiresAt")
	if !okI || !okE || issuedAt <= 0 || issuedAt > expiresAt || expiresAt-issuedAt > maxRendezvousWindowMs {
		return bad()
	}
	if expiresAt <= nowMs {
		return nil, rvErr(http.StatusBadRequest, "bundle-expired")
	}
	if issuedAt > nowMs+rendezvousSkewMs {
		return bad()
	}

	capsRaw, ok := obj["capabilities"].([]any)
	if !ok || len(capsRaw) == 0 || len(capsRaw) > 16 {
		return nil, rvErr(http.StatusBadRequest, "invalid-capability")
	}
	seenCap := map[string]bool{}
	for _, cv := range capsRaw {
		cs, ok := cv.(string)
		if !ok || cs == "" || len(cs) > 64 || seenCap[cs] {
			return nil, rvErr(http.StatusBadRequest, "invalid-capability")
		}
		seenCap[cs] = true
	}
	if !seenCap[capabilityP2PV1] || seenCap["transport.quic.v1"] || seenCap["transport.nat-hole-punch.v1"] {
		return nil, rvErr(http.StatusBadRequest, "invalid-capability")
	}

	candsRaw, ok := obj["candidates"].([]any)
	if !ok {
		return bad()
	}
	if len(candsRaw) > maxRendezvousCandidates {
		return nil, rvErr(http.StatusBadRequest, "too-many-candidates")
	}
	seenTuple := map[string]map[string]any{}
	seenID := map[string]bool{}
	for _, cv := range candsRaw {
		cand, ok := cv.(map[string]any)
		if !ok {
			return nil, rvErr(http.StatusBadRequest, "invalid-candidate")
		}
		if rvErr := validateRendezvousCandidate(cand, expiresAt); rvErr != nil {
			return nil, rvErr
		}
		id, _ := rvString(cand, "candidateId")
		if seenID[id] {
			return nil, rvErr(http.StatusBadRequest, "invalid-candidate")
		}
		seenID[id] = true
		tkey := candDedupKey(cand)
		if prev, dup := seenTuple[tkey]; dup {
			if candNonExpiryFields(prev) != candNonExpiryFields(cand) {
				return nil, rvErr(http.StatusBadRequest, "invalid-candidate")
			}
		}
		seenTuple[tkey] = cand
	}

	return &verifiedBundle{
		raw:          raw,
		unsignedJCS:  jcsBytes,
		contentHash:  sha256.Sum256(jcsBytes),
		catalogHash:  sha256.Sum256(catalogJCS),
		hostIdentity: hostIdentity,
		bootID:       bootID,
		nonce:        nonce,
		generation:   generation,
		issuedAt:     issuedAt,
		expiresAt:    expiresAt,
		candidateCnt: len(candsRaw),
	}, nil
}

func candDedupKey(c map[string]any) string {
	origin, _ := rvString(c, "origin")
	transport, _ := rvString(c, "transport")
	carrier, _ := rvString(c, "carrier")
	ctype, _ := rvString(c, "candidateType")
	return origin + "\x1f" + transport + "\x1f" + carrier + "\x1f" + ctype
}

func candNonExpiryFields(c map[string]any) string {
	j, _ := jcsMarshal(map[string]any{
		"candidateId":   c["candidateId"],
		"candidateType": c["candidateType"],
		"addressFamily": c["addressFamily"],
		"transport":     c["transport"],
		"carrier":       c["carrier"],
		"tcpMode":       c["tcpMode"],
		"tier":          c["tier"],
		"origin":        c["origin"],
	})
	return string(j)
}

func isValidDNSName(host string) bool {
	if len(host) == 0 || len(host) > 253 || strings.HasSuffix(host, ".") {
		return false
	}
	for _, label := range strings.Split(host, ".") {
		if !dnsLabelPattern.MatchString(label) {
			return false
		}
	}
	return true
}

func isLANAddr(addr netip.Addr) bool {
	for _, p := range lanPrefixes {
		if p.Contains(addr) {
			return true
		}
	}
	return false
}

func canonicalCandidateTier(ctype, transport, carrier, tcpMode, scheme string, addr netip.Addr, isIP bool) (int64, bool) {
	lan := isIP && isLANAddr(addr)
	if ctype == "relay" {
		if transport == "tcp" && carrier == "websocket" && tcpMode == "passive" && scheme == "wss" && !lan {
			return 3, true
		}
		return 0, false
	}
	if transport == "tcp" && carrier == "websocket" && tcpMode == "passive" {
		if ctype != "host" {
			return 0, false
		}
		if lan {
			return 0, true
		}
		if scheme == "wss" {
			return 1, true
		}
		return 0, false
	}
	if transport == "udp" && carrier == "quic" && !lan {
		return 2, true
	}
	return 0, false
}

func validateRendezvousCandidate(c map[string]any, bundleExpiresAt int64) *rendezvousError {
	bad := func() *rendezvousError { return rvErr(http.StatusBadRequest, "invalid-candidate") }
	id, ok := rvString(c, "candidateId")
	if !ok || !candidateIDPattern.MatchString(id) {
		return bad()
	}
	ctype, ok := rvString(c, "candidateType")
	if !ok || (ctype != "host" && ctype != "server-reflexive" && ctype != "relay") {
		return bad()
	}
	af, ok := rvString(c, "addressFamily")
	if !ok || (af != "ipv4" && af != "ipv6" && af != "any") {
		return bad()
	}
	transport, ok := rvString(c, "transport")
	if !ok || (transport != "tcp" && transport != "udp") {
		return bad()
	}
	carrier, ok := rvString(c, "carrier")
	if !ok || (carrier != "websocket" && carrier != "quic") {
		return bad()
	}
	tcpMode := ""
	if rawMode, present := c["tcpMode"]; present && rawMode != nil {
		modeStr, ok := rawMode.(string)
		if !ok {
			return bad()
		}
		tcpMode = modeStr
	}
	if transport == "tcp" {
		if carrier != "websocket" || (tcpMode != "passive" && tcpMode != "simultaneous-open") {
			return bad()
		}
	} else {
		if carrier != "quic" || tcpMode != "" {
			return bad()
		}
	}
	tier, okT := rvInt(c, "tier")
	if !okT || tier < 0 || tier > 3 {
		return bad()
	}
	if expRaw, present := c["expiresAt"]; present && expRaw != nil {
		exp, ok := rvInt(c, "expiresAt")
		if !ok || exp <= 0 || exp > bundleExpiresAt {
			return bad()
		}
	}

	origin, ok := rvString(c, "origin")
	if !ok || len(origin) == 0 || len(origin) > 512 || strings.ContainsAny(origin, " \t\r\n@?#") {
		return bad()
	}
	u, err := url.Parse(origin)
	if err != nil || (u.Scheme != "ws" && u.Scheme != "wss") {
		return bad()
	}
	if u.Opaque != "" || u.User != nil || u.Path != "" || u.RawQuery != "" || u.ForceQuery || u.Fragment != "" || u.RawFragment != "" {
		return bad()
	}
	if _, _, err := net.SplitHostPort(u.Host); err != nil {
		return bad()
	}
	host := u.Hostname()
	portStr := u.Port()
	portNum, err := strconv.Atoi(portStr)
	if err != nil || portNum < 1 || portNum > 65535 || strconv.Itoa(portNum) != portStr || host == "" || strings.Contains(host, "%") {
		return bad()
	}

	parsedAddr, addrErr := netip.ParseAddr(host)
	addr, isIP := parsedAddr, addrErr == nil
	switch af {
	case "ipv4":
		if !isIP || !addr.Is4() || addr.String() != host {
			return bad()
		}
	case "ipv6":
		if !isIP || !addr.Is6() || addr.Is4In6() || addr.String() != host || !strings.HasPrefix(u.Host, "[") {
			return bad()
		}
	case "any":
		if isIP || !isValidDNSName(host) {
			return bad()
		}
	}
	if isIP && (addr.IsUnspecified() || addr.IsLoopback() || addr.IsMulticast()) {
		return bad()
	}
	wantTier, ok := canonicalCandidateTier(ctype, transport, carrier, tcpMode, u.Scheme, addr, isIP)
	if !ok || wantTier != tier {
		return bad()
	}
	return nil
}

type rendezvousEntry struct {
	leaseID            string
	rawBundle          json.RawMessage
	contentHash        [32]byte
	catalogHash        [32]byte
	bootID             string
	generation         int64
	issuedAt           int64
	expiresAt          int64
	readTokenSHA256    [32]byte
	readTokenExpiresAt int64
	nonces             map[string]int64
	observedIP         string
	observedPort       int
}

func (e *rendezvousEntry) expired(nowMs int64) bool { return e.expiresAt <= nowMs }

type rendezvousStore struct {
	mu           sync.Mutex
	now          func() time.Time
	entries      map[string]*rendezvousEntry
	storage      rendezvousSnapshotStorage
	shared       *sharedDirectory
	durable      bool
	storageErr   error
	maxEntries   int
	pubIPLimit   int
	pubHostLimit int
	getIPLimit   int
	getHostLimit int
	pubIP        *windowLimiter
	pubHost      *windowLimiter
	getIP        *windowLimiter
	getHost      *windowLimiter
	lastSweepMs  int64
}

func newRendezvousStore(now func() time.Time) *rendezvousStore {
	return &rendezvousStore{
		now:          now,
		entries:      make(map[string]*rendezvousEntry),
		maxEntries:   defaultRendezvousMaxEntries,
		pubIPLimit:   120,
		pubHostLimit: 30,
		getIPLimit:   300,
		getHostLimit: 120,
		pubIP:        newWindowLimiter(120, now),
		pubHost:      newWindowLimiter(30, now),
		getIP:        newWindowLimiter(300, now),
		getHost:      newWindowLimiter(120, now),
		storage:      memoryRendezvousSnapshotStorage{},
	}
}

func (st *rendezvousStore) sweepExpiredLocked(nowMs int64) {
	for id, e := range st.entries {
		if e.expired(nowMs) {
			delete(st.entries, id)
		}
	}
	st.lastSweepMs = nowMs
}

func (st *rendezvousStore) evictLease(leaseID string) {
	st.mu.Lock()
	defer st.mu.Unlock()
	for id, e := range st.entries {
		if e.leaseID == leaseID {
			delete(st.entries, id)
		}
	}
	if st.durable && st.storageErr == nil {
		if err := st.persistLocked(); err != nil {
			st.storageErr = err
		}
	}
}

func rendezvousLimitResult(retry time.Duration) (int, any) {
	if retry > 0 {
		return http.StatusTooManyRequests, controlError(errorCodeRateLimited, retry.Milliseconds())
	}
	return http.StatusTooManyRequests, errorBody(errorCodeRateLimited)
}

func rendezvousRequestHTTPS(r *http.Request) bool {
	if r.TLS != nil || netutil.IsLoopbackHost(clientIP(r)) {
		return true
	}
	return netutil.IsLoopbackRemote(r.RemoteAddr) && strings.EqualFold(strings.TrimSpace(r.Header.Get("x-forwarded-proto")), "https")
}

func (s *Server) handleRendezvousBundle(w http.ResponseWriter, r *http.Request) {
	switch r.Method {
	case http.MethodPut:
		s.handleRendezvousPublish(w, r)
	case http.MethodGet:
		s.handleRendezvousFetch(w, r)
	default:
		writeErr(w, http.StatusMethodNotAllowed, "method-not-allowed")
	}
}

func (s *Server) writeRendezvousError(w http.ResponseWriter, err *rendezvousError) {
	if err.retryAfter > 0 {
		writeJSON(w, err.status, controlError(err.code, err.retryAfter.Milliseconds()))
		return
	}
	writeErr(w, err.status, err.code)
}

func (s *Server) handleRendezvousPublish(w http.ResponseWriter, r *http.Request) {
	st := s.rendezvous
	if st == nil {
		writeErr(w, http.StatusServiceUnavailable, "unavailable")
		return
	}
	if !rendezvousRequestHTTPS(r) {
		writeErr(w, http.StatusForbidden, "tls-required")
		return
	}
	ip := clientIP(r)
	limited, retry, rateErr := st.spendIPRate(r.Context(), true, "ip:"+ip)
	if rateErr != nil {
		writeErr(w, http.StatusServiceUnavailable, "unavailable")
		return
	}
	if limited {
		s.writeRendezvousError(w, &rendezvousError{status: http.StatusTooManyRequests, code: errorCodeRateLimited, retryAfter: retry})
		return
	}

	leaseID := r.Header.Get("X-Relay-Lease-Id")
	secret := netutil.BearerToken(r.Header.Get("authorization"))
	if !idPattern.MatchString(leaseID) || !secretPattern.MatchString(secret) {
		writeErr(w, http.StatusForbidden, errorCodeAuthFailed)
		return
	}
	lease, found, err := s.leases.Lookup(r.Context(), leaseID)
	if err != nil {
		s.log.Error("rendezvous lease lookup failed", "detail", err.Error())
		writeErr(w, http.StatusInternalServerError, "internal")
		return
	}
	if !found || !secretMatches(lease.SecretSHA256, secret) {
		writeErr(w, http.StatusForbidden, errorCodeAuthFailed)
		return
	}
	if lease.ReleasedAt != nil || s.now().Unix()-lease.ClaimedAt > int64(ClaimTTL/time.Second) {
		writeErr(w, http.StatusForbidden, errorCodeLeaseStale)
		return
	}

	pathID := strings.TrimPrefix(r.URL.Path, rendezvousBundlePrefix)
	if !hostIdentityPattern.MatchString(pathID) {
		writeErr(w, http.StatusBadRequest, errorCodeInvalidParams)
		return
	}
	raw, err := io.ReadAll(io.LimitReader(r.Body, maxRendezvousBodyBytes+1))
	if err != nil {
		writeErr(w, http.StatusBadRequest, "invalid-bundle")
		return
	}
	if len(raw) > maxRendezvousBodyBytes {
		writeErr(w, http.StatusRequestEntityTooLarge, "body-too-large")
		return
	}
	nowMs := s.now().UnixMilli()
	b, rvErr := parseAndVerifyBundle(raw, pathID, nowMs)
	if rvErr != nil {
		s.writeRendezvousError(w, rvErr)
		return
	}

	customToken := r.Header.Get("X-Rendezvous-Read-Token")
	if customToken != "" {
		if !readTokenPattern.MatchString(customToken) {
			writeErr(w, http.StatusBadRequest, errorCodeInvalidParams)
			return
		}
		decoded, err := decodeStrictB64URL(customToken)
		if err != nil || len(decoded) < 16 {
			writeErr(w, http.StatusBadRequest, errorCodeInvalidParams)
			return
		}
	}

	obsIP, obsPortStr, splitErr := net.SplitHostPort(r.RemoteAddr)
	obsPort := 0
	if splitErr == nil {
		obsPort, _ = strconv.Atoi(obsPortStr)
	} else {
		obsIP = netutil.PeerHost(r.RemoteAddr)
	}

	published := false
	status, resp := st.withEntry(r.Context(), pathID, leaseID, secret, func(st *rendezvousStore) (int, any) {
		nowMs := st.now().UnixMilli()
		if b.expiresAt <= nowMs {
			return 400, errorBody("bundle-expired")
		}
		if b.issuedAt > nowMs+rendezvousSkewMs {
			return 400, errorBody("invalid-bundle")
		}
		if nowMs-st.lastSweepMs >= 1000 || len(st.entries) >= st.maxEntries {
			st.sweepExpiredLocked(nowMs)
		}
		existing := st.entries[b.hostIdentity]
		if existing != nil && existing.expired(nowMs) {
			delete(st.entries, b.hostIdentity)
			existing = nil
		}
		if existing != nil && existing.leaseID != leaseID {
			return http.StatusForbidden, errorBody("lease-mismatch")
		}
		// Only the lease bound to this hostIdentity may spend its publish budget.
		if cnt, retry := st.pubHost.peek("host:" + pathID); cnt >= st.pubHostLimit {
			return rendezvousLimitResult(retry)
		}
		st.pubHost.spend("host:" + pathID)
		if existing != nil {
			if existing.bootID == b.bootID {
				if existing.generation == b.generation {
					if existing.contentHash == b.contentHash {
						idemResp := map[string]any{
							"ok": true, "hostIdentity": b.hostIdentity,
							"generation": existing.generation, "expiresAt": existing.expiresAt,
						}
						if existing.readTokenExpiresAt > nowMs {
							idemResp["readTokenExpiresAt"] = existing.readTokenExpiresAt
						}
						return http.StatusOK, idemResp
					}
					// Same-generation renewal may strictly extend expiresAt with a reasonably
					// refreshed issuedAt and a fresh nonce; other signed catalog fields stay identical.
					if b.expiresAt <= existing.expiresAt || existing.catalogHash != b.catalogHash {
						return http.StatusConflict, errorBody("equivocation")
					}
				}
				if b.generation < existing.generation {
					return http.StatusConflict, errorBody("generation-rollback")
				}
			}
			if _, seen := existing.nonces[b.nonce]; seen {
				return http.StatusConflict, errorBody("nonce-replayed")
			}
		} else if len(st.entries) >= st.maxEntries {
			return http.StatusTooManyRequests, errorBody(errorCodeRateLimited)
		}

		entry := &rendezvousEntry{
			leaseID:      leaseID,
			rawBundle:    json.RawMessage(append([]byte(nil), b.raw...)),
			contentHash:  b.contentHash,
			catalogHash:  b.catalogHash,
			bootID:       b.bootID,
			generation:   b.generation,
			issuedAt:     b.issuedAt,
			expiresAt:    b.expiresAt,
			nonces:       map[string]int64{},
			observedIP:   obsIP,
			observedPort: obsPort,
		}
		if existing != nil {
			for nonce, exp := range existing.nonces {
				if exp > nowMs {
					entry.nonces[nonce] = exp
				}
			}
		}
		if len(entry.nonces) >= maxRendezvousNoncesPerHost {
			return http.StatusTooManyRequests, errorBody(errorCodeRateLimited)
		}
		entry.nonces[b.nonce] = b.expiresAt + rendezvousSkewMs

		okResp := map[string]any{
			"ok": true, "hostIdentity": b.hostIdentity,
			"generation": b.generation, "expiresAt": b.expiresAt,
		}
		switch {
		case customToken != "":
			entry.readTokenSHA256 = sha256.Sum256([]byte(customToken))
			entry.readTokenExpiresAt = nowMs + rendezvousReadTokenTTLMs
			okResp["readToken"] = customToken
			okResp["readTokenExpiresAt"] = entry.readTokenExpiresAt
		case existing != nil && existing.readTokenExpiresAt > nowMs:
			entry.readTokenSHA256 = existing.readTokenSHA256
			entry.readTokenExpiresAt = existing.readTokenExpiresAt
			okResp["readTokenExpiresAt"] = entry.readTokenExpiresAt
		default:
			generated := make([]byte, 32)
			if _, err := rand.Read(generated); err != nil {
				return http.StatusInternalServerError, errorBody("internal")
			}
			tokenStr := base64.RawURLEncoding.EncodeToString(generated)
			entry.readTokenSHA256 = sha256.Sum256([]byte(tokenStr))
			entry.readTokenExpiresAt = nowMs + rendezvousReadTokenTTLMs
			okResp["readToken"] = tokenStr
			okResp["readTokenExpiresAt"] = entry.readTokenExpiresAt
		}
		st.entries[b.hostIdentity] = entry
		published = true
		return http.StatusOK, okResp
	})
	if published && status == http.StatusOK {
		prefix := b.hostIdentity
		if len(prefix) > 8 {
			prefix = prefix[:8]
		}
		s.log.Info("rendezvous bundle published", "host", prefix, "generation", b.generation, "candidates", b.candidateCnt)
	}
	writeJSON(w, status, resp)
}

func (s *Server) handleRendezvousFetch(w http.ResponseWriter, r *http.Request) {
	st := s.rendezvous
	if st == nil {
		writeErr(w, http.StatusServiceUnavailable, "unavailable")
		return
	}
	if !rendezvousRequestHTTPS(r) {
		writeErr(w, http.StatusForbidden, "tls-required")
		return
	}
	ip := clientIP(r)
	limited, retry, rateErr := st.spendIPRate(r.Context(), false, "ip:"+ip)
	if rateErr != nil {
		writeErr(w, http.StatusServiceUnavailable, "unavailable")
		return
	}
	if limited {
		s.writeRendezvousError(w, &rendezvousError{status: http.StatusTooManyRequests, code: errorCodeRateLimited, retryAfter: retry})
		return
	}

	pathID := strings.TrimPrefix(r.URL.Path, rendezvousBundlePrefix)
	if !hostIdentityPattern.MatchString(pathID) {
		writeErr(w, http.StatusNotFound, "bundle-unavailable")
		return
	}
	token := netutil.BearerToken(r.Header.Get("authorization"))
	var presentedHash [32]byte
	if token != "" {
		presentedHash = sha256.Sum256([]byte(token))
	}

	if token == "" {
		writeErr(w, http.StatusUnauthorized, errorCodeAuthFailed)
		return
	}

	status, resp := st.withEntry(r.Context(), pathID, "", "", func(st *rendezvousStore) (int, any) {
		nowMs := st.now().UnixMilli()
		if nowMs-st.lastSweepMs >= 1000 {
			st.sweepExpiredLocked(nowMs)
		}
		entry := st.entries[pathID]
		if entry == nil || entry.expired(nowMs) {
			if entry != nil {
				delete(st.entries, pathID)
			}
			dummy := [32]byte{}
			subtle.ConstantTimeCompare(presentedHash[:], dummy[:])
			return http.StatusNotFound, errorBody("bundle-unavailable")
		}
		// Validate the read token before touching the per-host budget so bad-token
		// floods from other IPs cannot starve legitimate readers.
		if subtle.ConstantTimeCompare(entry.readTokenSHA256[:], presentedHash[:]) != 1 || entry.readTokenExpiresAt <= nowMs {
			return http.StatusUnauthorized, errorBody(errorCodeAuthFailed)
		}
		if cnt, retry := st.getHost.peek("host:" + pathID); cnt >= st.getHostLimit {
			return rendezvousLimitResult(retry)
		}
		st.getHost.spend("host:" + pathID)

		fetchResp := map[string]any{"bundle": entry.rawBundle}
		if entry.observedIP != "" {
			fetchResp["observed"] = map[string]any{"ip": entry.observedIP, "port": entry.observedPort}
		}
		return http.StatusOK, fetchResp
	})
	writeJSON(w, status, resp)
}
