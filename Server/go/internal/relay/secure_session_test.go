package relay

import (
	"bytes"
	"crypto/aes"
	"crypto/cipher"
	"crypto/ecdh"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"crypto/x509"
	"encoding/base64"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"math/big"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
	"unicode/utf8"
)

// Test-only vectors and helpers for secure.session.v1; none of these helpers are
// production Rendezvous or session functionality.

type secureVecAEADCase struct {
	Name          string `json:"name"`
	Note          string `json:"note"`
	Direction     string `json:"direction"`
	DirectionByte uint8  `json:"directionByte"`
	Counter       string `json:"counter"`
	CounterHex16  string `json:"counterHex16"`
	KeyHex        string `json:"keyHex"`
	IVBaseHex     string `json:"ivBaseHex"`
	NonceHex      string `json:"nonceHex"`
	AADHex        string `json:"aadHex"`
	JSONUTF8      string `json:"jsonUtf8"`
	JSONUTF8Hex   string `json:"jsonUtf8Hex"`
	PlaintextHex  string `json:"plaintextHex"`
	CiphertextHex string `json:"ciphertextHex"`
	TagHex        string `json:"tagHex"`
	BodyHex       string `json:"bodyHex"`
	FrameHex      string `json:"frameHex"`
}

type secureVectorsFixture struct {
	Format   string   `json:"format"`
	Version  int      `json:"version"`
	Contract string   `json:"contract"`
	Notes    []string `json:"notes"`
	Scalars  struct {
		HostStatic   string `json:"skHostStatic"`
		ClientStatic string `json:"skClientStatic"`
		EC           string `json:"eC"`
		ES           string `json:"eS"`
	} `json:"scalarsHex"`
	PublicKeys struct {
		HostSPKIDERHex           string `json:"hostSPKIDERHex"`
		HostPublicKeyBase64URL   string `json:"hostPublicKeyBase64Url"`
		HostIdentity             string `json:"hostIdentity"`
		HostIdentityDigestHex    string `json:"hostIdentityDigestHex"`
		DeviceSPKIDERHex         string `json:"deviceSPKIDERHex"`
		DevicePublicKeyBase64URL string `json:"devicePublicKeyBase64Url"`
		ClientEphPointHex        string `json:"clientEphPointHex"`
		HostEphPointHex          string `json:"hostEphPointHex"`
	} `json:"publicKeys"`
	HandshakeInputs struct {
		DeviceID        string `json:"deviceId"`
		DeviceIDUTF8Hex string `json:"deviceIdUtf8Hex"`
		NonceCHex       string `json:"nonceCHex"`
		NonceSHex       string `json:"nonceSHex"`
	} `json:"handshakeInputs"`
	ECDH struct {
		ZHex string `json:"zHex"`
	} `json:"ecdh"`
	Transcript struct {
		BytesHex      string `json:"bytesHex"`
		ByteLength    int    `json:"byteLength"`
		HashHex       string `json:"hashHex"`
		HashBase64URL string `json:"hashBase64Url"`
		SessionID     string `json:"sessionId"`
	} `json:"transcript"`
	HKDF struct {
		SaltHex      string `json:"saltHex"`
		PRKHex       string `json:"prkHex"`
		KConfirmCHex string `json:"kConfirmCHex"`
		KConfirmSHex string `json:"kConfirmSHex"`
		KC2SHex      string `json:"kC2SHex"`
		KS2CHex      string `json:"kS2CHex"`
		IVC2SHex     string `json:"ivC2SHex"`
		IVS2CHex     string `json:"ivS2CHex"`
	} `json:"hkdf"`
	Auth struct {
		ServerMessageHex string `json:"serverMessageHex"`
		ClientMessageHex string `json:"clientMessageHex"`
		ServerConfirmHex string `json:"serverConfirmHex"`
		ClientConfirmHex string `json:"clientConfirmHex"`
	} `json:"auth"`
	HandshakeFrames struct {
		Flight1Hex       string `json:"flight1Hex"`
		Flight2SampleHex string `json:"flight2SampleHex"`
		Flight3SampleHex string `json:"flight3SampleHex"`
	} `json:"handshakeFrames"`
	AEAD     []secureVecAEADCase `json:"aead"`
	Negative struct {
		CompressedPrefixPointHex   string `json:"compressedPrefixPointHex"`
		InfinityPrefixPointHex     string `json:"infinityPrefixPointHex"`
		OffCurvePointHex           string `json:"offCurvePointHex"`
		XCoordinateEqualsPPointHex string `json:"xCoordinateEqualsPPointHex"`
		WrongDeviceID              string `json:"wrongDeviceId"`
		BadClientConfirmFlight3Hex string `json:"badClientConfirmFlight3Hex"`
	} `json:"negative"`
}

func loadSecureVectors(t *testing.T) secureVectorsFixture {
	t.Helper()
	path := filepath.Join("..", "..", "..", "..", "docs", "transport-secure-v1-vectors.json")
	raw, err := os.ReadFile(path)
	if err != nil {
		t.Fatalf("read secure vectors %s: %v", path, err)
	}
	var v secureVectorsFixture
	if err := json.Unmarshal(raw, &v); err != nil {
		t.Fatalf("unmarshal secure vectors: %v", err)
	}
	return v
}

func svHex(t *testing.T, s string) []byte {
	t.Helper()
	if s != strings.ToLower(s) {
		t.Fatalf("hex string is not lowercase: %q", s)
	}
	b, err := hex.DecodeString(s)
	if err != nil {
		t.Fatalf("invalid hex %q: %v", s, err)
	}
	return b
}

func svHexEq(t *testing.T, label string, got []byte, wantHex string) {
	t.Helper()
	want := svHex(t, wantHex)
	if !bytes.Equal(got, want) {
		t.Fatalf("%s mismatch:\n got: %x\nwant: %x", label, got, want)
	}
}

func svHMACSHA256(key, data []byte) []byte {
	mac := hmac.New(sha256.New, key)
	_, _ = mac.Write(data)
	return mac.Sum(nil)
}

func svSHA256(parts ...[]byte) []byte {
	h := sha256.New()
	for _, p := range parts {
		_, _ = h.Write(p)
	}
	return h.Sum(nil)
}

func svHKDFExpandSHA256(prk, info []byte, length int) []byte {
	if length <= 0 || length > 255*sha256.Size {
		panic("invalid HKDF expand length")
	}
	out := make([]byte, 0, length)
	var prev []byte
	for block := byte(1); len(out) < length; block++ {
		msg := make([]byte, 0, len(prev)+len(info)+1)
		msg = append(msg, prev...)
		msg = append(msg, info...)
		msg = append(msg, block)
		prev = svHMACSHA256(prk, msg)
		out = append(out, prev...)
	}
	return out[:length]
}

func svHKDFLabelInfo(t *testing.T, label string, transcriptHash []byte) []byte {
	t.Helper()
	if strings.ContainsRune(label, '\n') || strings.ContainsRune(label, '\r') {
		t.Fatalf("HKDF label %q must not contain a newline", label)
	}
	if len(label) > 32 {
		t.Fatalf("HKDF label %q exceeds 32 bytes", label)
	}
	if len(transcriptHash) != 32 {
		t.Fatalf("transcriptHash length = %d, want 32", len(transcriptHash))
	}
	info := append([]byte(label), transcriptHash...)
	return info
}

func svECDHPrivateKey(t *testing.T, hexScalar string) *ecdh.PrivateKey {
	t.Helper()
	k, err := ecdh.P256().NewPrivateKey(svHex(t, hexScalar))
	if err != nil {
		t.Fatalf("invalid P-256 private scalar: %v", err)
	}
	return k
}

func svValidateSEC1UncompressedP256(point []byte) (x, y *big.Int, err error) {
	if len(point) != 65 {
		return nil, nil, errSecureVecPoint("length != 65")
	}
	if point[0] != 0x04 {
		return nil, nil, errSecureVecPoint("prefix is not 0x04")
	}
	curve := elliptic.P256()
	x = new(big.Int).SetBytes(point[1:33])
	y = new(big.Int).SetBytes(point[33:65])
	if x.Cmp(curve.Params().P) >= 0 || y.Cmp(curve.Params().P) >= 0 {
		return nil, nil, errSecureVecPoint("coordinate >= p")
	}
	if x.Sign() == 0 && y.Sign() == 0 {
		return nil, nil, errSecureVecPoint("point at infinity")
	}
	if !curve.IsOnCurve(x, y) {
		return nil, nil, errSecureVecPoint("point not on P-256")
	}
	return x, y, nil
}

type errSecureVecPoint string

func (e errSecureVecPoint) Error() string { return "invalid P-256 SEC1 point: " + string(e) }

func svECDSAVerifyRawSHA256(pub *ecdsa.PublicKey, msg, sig64 []byte) bool {
	if len(sig64) != 64 || pub == nil || pub.Curve != elliptic.P256() {
		return false
	}
	n := pub.Curve.Params().N
	r := new(big.Int).SetBytes(sig64[:32])
	s := new(big.Int).SetBytes(sig64[32:])
	if r.Sign() == 0 || s.Sign() == 0 || r.Cmp(n) >= 0 || s.Cmp(n) >= 0 {
		return false
	}
	digest := sha256.Sum256(msg)
	return ecdsa.Verify(pub, digest[:], r, s)
}

func svECDSARawSign(t *testing.T, priv *ecdsa.PrivateKey, msg []byte) []byte {
	t.Helper()
	digest := sha256.Sum256(msg)
	r, s, err := ecdsa.Sign(rand.Reader, priv, digest[:])
	if err != nil {
		t.Fatalf("ecdsa sign: %v", err)
	}
	out := make([]byte, 64)
	r.FillBytes(out[:32])
	s.FillBytes(out[32:])
	return out
}

func svPrivateECDSAKey(t *testing.T, hexScalar string) *ecdsa.PrivateKey {
	t.Helper()
	d := new(big.Int).SetBytes(svHex(t, hexScalar))
	curve := elliptic.P256()
	if d.Sign() == 0 || d.Cmp(curve.Params().N) >= 0 {
		t.Fatalf("scalar out of P-256 range")
	}
	x, y := curve.ScalarBaseMult(d.Bytes())
	return &ecdsa.PrivateKey{
		PublicKey: ecdsa.PublicKey{Curve: curve, X: x, Y: y},
		D:         d,
	}
}

func svParseECDSASPKI(t *testing.T, der []byte) *ecdsa.PublicKey {
	t.Helper()
	parsed, err := x509.ParsePKIXPublicKey(der)
	if err != nil {
		t.Fatalf("parse SPKI DER: %v", err)
	}
	pub, ok := parsed.(*ecdsa.PublicKey)
	if !ok || pub.Curve != elliptic.P256() {
		t.Fatalf("SPKI key is not an ECDSA P-256 public key")
	}
	return pub
}

func svBuildFlight1(deviceID string, nonceC, clientEphPoint []byte) []byte {
	out := make([]byte, 0, 8+len(deviceID)+32+65)
	out = append(out, 'W', 'S', 'E', 'C', 0x01, 0x01)
	var lenBuf [2]byte
	binary.BigEndian.PutUint16(lenBuf[:], uint16(len(deviceID)))
	out = append(out, lenBuf[:]...)
	out = append(out, deviceID...)
	out = append(out, nonceC...)
	out = append(out, clientEphPoint...)
	return out
}

func svBuildTranscript(hostDigest, deviceID, nonceC, nonceS, clientEph, hostEph, deviceSPKISHA256 []byte) []byte {
	out := make([]byte, 0, 312)
	out = append(out, []byte("WhaleSecureSessionTranscriptV1\n")...)
	out = append(out, 0x01)
	out = append(out, hostDigest...)
	var lenBuf [2]byte
	binary.BigEndian.PutUint16(lenBuf[:], uint16(len(deviceID)))
	out = append(out, lenBuf[:]...)
	out = append(out, deviceID...)
	out = append(out, nonceC...)
	out = append(out, nonceS...)
	out = append(out, clientEph...)
	out = append(out, hostEph...)
	out = append(out, deviceSPKISHA256...)
	return out
}

type svDerivedKeys struct {
	salt      []byte
	prk       []byte
	kConfirmC []byte
	kConfirmS []byte
	kC2S      []byte
	kS2C      []byte
	ivC2S     []byte
	ivS2C     []byte
}

func svDeriveKeys(t *testing.T, z, nonceC, nonceS, transcriptHash []byte) svDerivedKeys {
	t.Helper()
	salt := svSHA256([]byte("WhaleSecureHKDFSaltV1\n"), nonceC, nonceS)
	prk := svHMACSHA256(salt, z)
	expand := func(label string, n int) []byte {
		return svHKDFExpandSHA256(prk, svHKDFLabelInfo(t, label, transcriptHash), n)
	}
	return svDerivedKeys{
		salt:      salt,
		prk:       prk,
		kConfirmC: expand("WhaleSecureConfirmC", 32),
		kConfirmS: expand("WhaleSecureConfirmS", 32),
		kC2S:      expand("WhaleSecureKeyC2S", 32),
		kS2C:      expand("WhaleSecureKeyS2C", 32),
		ivC2S:     expand("WhaleSecureIVC2S", 12),
		ivS2C:     expand("WhaleSecureIVS2C", 12),
	}
}

func TestSecureSessionVectorsMetadataAndIdentities(t *testing.T) {
	v := loadSecureVectors(t)
	if v.Format != "whale.transport-secure-v1-vectors" || v.Version != 1 || v.Contract != "secure.session.v1" {
		t.Fatalf("unexpected vector header: format=%q version=%d contract=%q", v.Format, v.Version, v.Contract)
	}
	if len(v.Notes) == 0 {
		t.Fatal("expected vector notes to document test-only constraints")
	}

	hostSPKI := svHex(t, v.PublicKeys.HostSPKIDERHex)
	deviceSPKI := svHex(t, v.PublicKeys.DeviceSPKIDERHex)
	hostB64, err := base64.RawURLEncoding.DecodeString(v.PublicKeys.HostPublicKeyBase64URL)
	if err != nil || !bytes.Equal(hostB64, hostSPKI) {
		t.Fatalf("hostPublicKeyBase64Url does not decode to hostSPKIDERHex (err=%v)", err)
	}
	deviceB64, err := base64.RawURLEncoding.DecodeString(v.PublicKeys.DevicePublicKeyBase64URL)
	if err != nil || !bytes.Equal(deviceB64, deviceSPKI) {
		t.Fatalf("devicePublicKeyBase64Url does not decode to deviceSPKIDERHex (err=%v)", err)
	}

	hostDigest := svSHA256(hostSPKI)
	svHexEq(t, "hostIdentityDigestHex", hostDigest, v.PublicKeys.HostIdentityDigestHex)
	if got := base64.RawURLEncoding.EncodeToString(hostDigest); got != v.PublicKeys.HostIdentity {
		t.Fatalf("hostIdentity = %q, want %q", got, v.PublicKeys.HostIdentity)
	}
	if idBytes, err := base64.RawURLEncoding.DecodeString(v.PublicKeys.HostIdentity); err != nil || len(idBytes) != 32 {
		t.Fatalf("hostIdentity must be 43-char unpadded base64url of 32B digest (err=%v)", err)
	}

	hostPriv := svPrivateECDSAKey(t, v.Scalars.HostStatic)
	devicePriv := svPrivateECDSAKey(t, v.Scalars.ClientStatic)
	hostDerivedSPKI, err := x509.MarshalPKIXPublicKey(&hostPriv.PublicKey)
	if err != nil || !bytes.Equal(hostDerivedSPKI, hostSPKI) {
		t.Fatalf("skHostStatic does not derive hostSPKIDERHex (err=%v)", err)
	}
	deviceDerivedSPKI, err := x509.MarshalPKIXPublicKey(&devicePriv.PublicKey)
	if err != nil || !bytes.Equal(deviceDerivedSPKI, deviceSPKI) {
		t.Fatalf("skClientStatic does not derive deviceSPKIDERHex (err=%v)", err)
	}
}

func TestSecureSessionVectorsECDHAndPointValidation(t *testing.T) {
	v := loadSecureVectors(t)
	eC := svECDHPrivateKey(t, v.Scalars.EC)
	eS := svECDHPrivateKey(t, v.Scalars.ES)

	clientEphPub := eC.PublicKey().Bytes()
	hostEphPub := eS.PublicKey().Bytes()
	svHexEq(t, "clientEphPoint", clientEphPub, v.PublicKeys.ClientEphPointHex)
	svHexEq(t, "hostEphPoint", hostEphPub, v.PublicKeys.HostEphPointHex)

	hostPoint := svHex(t, v.PublicKeys.HostEphPointHex)
	clientPoint := svHex(t, v.PublicKeys.ClientEphPointHex)
	if _, _, err := svValidateSEC1UncompressedP256(clientPoint); err != nil {
		t.Fatalf("clientEphPoint failed SEC1 validation: %v", err)
	}
	if _, _, err := svValidateSEC1UncompressedP256(hostPoint); err != nil {
		t.Fatalf("hostEphPoint failed SEC1 validation: %v", err)
	}

	zClientSide, err := eC.ECDH(mustECDHPublicKey(t, hostPoint))
	if err != nil {
		t.Fatalf("eC ECDH hostEphPoint: %v", err)
	}
	zHostSide, err := eS.ECDH(mustECDHPublicKey(t, clientPoint))
	if err != nil {
		t.Fatalf("eS ECDH clientEphPoint: %v", err)
	}
	if len(zClientSide) != 32 || len(zHostSide) != 32 {
		t.Fatalf("ECDH shared secret must be fixed 32-byte big-endian X coordinate, got %d and %d", len(zClientSide), len(zHostSide))
	}
	svHexEq(t, "eC ECDH Z", zClientSide, v.ECDH.ZHex)
	svHexEq(t, "eS ECDH Z", zHostSide, v.ECDH.ZHex)

	for name, badHex := range map[string]string{
		"compressed-prefix": v.Negative.CompressedPrefixPointHex,
		"infinity-prefix":   v.Negative.InfinityPrefixPointHex,
		"off-curve":         v.Negative.OffCurvePointHex,
		"x-equals-p":        v.Negative.XCoordinateEqualsPPointHex,
	} {
		t.Run(name, func(t *testing.T) {
			bad := svHex(t, badHex)
			if _, _, err := svValidateSEC1UncompressedP256(bad); err == nil {
				t.Fatalf("validator accepted %s point", name)
			}
			if _, err := ecdh.P256().NewPublicKey(bad); err == nil {
				t.Fatalf("crypto/ecdh accepted %s point", name)
			}
		})
	}

	trailing := append(append([]byte(nil), hostPoint...), 0x00)
	if _, _, err := svValidateSEC1UncompressedP256(trailing); err == nil {
		t.Fatal("trailing byte after 65B SEC1 point must be rejected")
	}
	if _, _, err := svValidateSEC1UncompressedP256(hostPoint[:64]); err == nil {
		t.Fatal("truncated 64B point must be rejected")
	}
}

func mustECDHPublicKey(t *testing.T, raw []byte) *ecdh.PublicKey {
	t.Helper()
	k, err := ecdh.P256().NewPublicKey(raw)
	if err != nil {
		t.Fatalf("NewPublicKey: %v", err)
	}
	return k
}

func TestSecureSessionVectorsTranscriptAndFlight1(t *testing.T) {
	v := loadSecureVectors(t)
	deviceID := []byte(v.HandshakeInputs.DeviceID)
	svHexEq(t, "deviceIdUtf8Hex", deviceID, v.HandshakeInputs.DeviceIDUTF8Hex)
	if len(deviceID) < 1 || len(deviceID) > 128 {
		t.Fatalf("deviceId UTF-8 length %d outside 1..128", len(deviceID))
	}
	nonceC := svHex(t, v.HandshakeInputs.NonceCHex)
	nonceS := svHex(t, v.HandshakeInputs.NonceSHex)
	clientEph := svHex(t, v.PublicKeys.ClientEphPointHex)
	hostEph := svHex(t, v.PublicKeys.HostEphPointHex)

	flight1 := svBuildFlight1(v.HandshakeInputs.DeviceID, nonceC, clientEph)
	svHexEq(t, "flight1Hex", flight1, v.HandshakeFrames.Flight1Hex)

	hostSPKI := svHex(t, v.PublicKeys.HostSPKIDERHex)
	deviceSPKI := svHex(t, v.PublicKeys.DeviceSPKIDERHex)
	hostDigest := svSHA256(hostSPKI)
	deviceSPKIDigest := svSHA256(deviceSPKI)
	if len(hostDigest) != 32 || len(deviceSPKIDigest) != 32 {
		t.Fatal("SPKI digests must be 32 bytes")
	}

	transcript := svBuildTranscript(hostDigest, deviceID, nonceC, nonceS, clientEph, hostEph, deviceSPKIDigest)
	svHexEq(t, "transcript.bytesHex", transcript, v.Transcript.BytesHex)
	if len(transcript) != v.Transcript.ByteLength {
		t.Fatalf("transcript length = %d, want %d", len(transcript), v.Transcript.ByteLength)
	}
	th := svSHA256(transcript)
	svHexEq(t, "transcript.hashHex", th, v.Transcript.HashHex)
	if got := base64.RawURLEncoding.EncodeToString(th); got != v.Transcript.HashBase64URL {
		t.Fatalf("transcript hash base64url = %q, want %q", got, v.Transcript.HashBase64URL)
	}
	sessionIDRaw := svSHA256([]byte("WhaleSecureSessionIdV1\n"), transcript)
	sessionID := base64.RawURLEncoding.EncodeToString(sessionIDRaw)
	if sessionID != v.Transcript.SessionID || len(sessionID) != 43 {
		t.Fatalf("sessionId = %q (len %d), want %q", sessionID, len(sessionID), v.Transcript.SessionID)
	}

	if v.Negative.WrongDeviceID == "" || v.Negative.WrongDeviceID == v.HandshakeInputs.DeviceID {
		t.Fatal("wrongDeviceId negative vector must be non-empty and distinct")
	}
	wrongFlight1 := svBuildFlight1(v.Negative.WrongDeviceID, nonceC, clientEph)
	if bytes.Equal(wrongFlight1, flight1) {
		t.Fatal("wrongDeviceId Flight 1 must differ from sample Flight 1")
	}
}

func TestSecureSessionVectorsHKDFAndConfirm(t *testing.T) {
	v := loadSecureVectors(t)
	th := svHex(t, v.Transcript.HashHex)
	z := svHex(t, v.ECDH.ZHex)
	nonceC := svHex(t, v.HandshakeInputs.NonceCHex)
	nonceS := svHex(t, v.HandshakeInputs.NonceSHex)

	k := svDeriveKeys(t, z, nonceC, nonceS, th)
	svHexEq(t, "hkdf.saltHex", k.salt, v.HKDF.SaltHex)
	svHexEq(t, "hkdf.prkHex", k.prk, v.HKDF.PRKHex)
	svHexEq(t, "hkdf.kConfirmCHex", k.kConfirmC, v.HKDF.KConfirmCHex)
	svHexEq(t, "hkdf.kConfirmSHex", k.kConfirmS, v.HKDF.KConfirmSHex)
	svHexEq(t, "hkdf.kC2SHex", k.kC2S, v.HKDF.KC2SHex)
	svHexEq(t, "hkdf.kS2CHex", k.kS2C, v.HKDF.KS2CHex)
	svHexEq(t, "hkdf.ivC2SHex", k.ivC2S, v.HKDF.IVC2SHex)
	svHexEq(t, "hkdf.ivS2CHex", k.ivS2C, v.HKDF.IVS2CHex)

	if len(k.ivC2S) != 12 || len(k.ivS2C) != 12 || bytes.Equal(k.ivC2S, k.ivS2C) {
		t.Fatal("direction IVs must be distinct 12-byte values")
	}
	for name, pair := range map[string][2][]byte{
		"confirm keys": {k.kConfirmC, k.kConfirmS},
		"traffic keys": {k.kC2S, k.kS2C},
	} {
		if bytes.Equal(pair[0], pair[1]) {
			t.Fatalf("%s must be independent", name)
		}
	}

	serverMsg := append([]byte("WhaleSecureServerAuthV1\n"), th...)
	clientMsg := append([]byte("WhaleSecureClientAuthV1\n"), th...)
	svHexEq(t, "auth.serverMessageHex", serverMsg, v.Auth.ServerMessageHex)
	svHexEq(t, "auth.clientMessageHex", clientMsg, v.Auth.ClientMessageHex)

	serverConfirm := svHMACSHA256(k.kConfirmS, append([]byte("WhaleSecureServerConfirmV1\n"), th...))
	clientConfirm := svHMACSHA256(k.kConfirmC, append([]byte("WhaleSecureClientConfirmV1\n"), th...))
	svHexEq(t, "auth.serverConfirmHex", serverConfirm, v.Auth.ServerConfirmHex)
	svHexEq(t, "auth.clientConfirmHex", clientConfirm, v.Auth.ClientConfirmHex)

	wantServerConfirm := svHex(t, v.Auth.ServerConfirmHex)
	wantClientConfirm := svHex(t, v.Auth.ClientConfirmHex)
	if subtle.ConstantTimeCompare(serverConfirm, wantServerConfirm) != 1 {
		t.Fatal("constant-time serverConfirm comparison failed")
	}
	if subtle.ConstantTimeCompare(clientConfirm, wantClientConfirm) != 1 {
		t.Fatal("constant-time clientConfirm comparison failed")
	}
}

func TestSecureSessionVectorsFlight2AndFlight3Signatures(t *testing.T) {
	v := loadSecureVectors(t)
	hostPub := svParseECDSASPKI(t, svHex(t, v.PublicKeys.HostSPKIDERHex))
	devicePub := svParseECDSASPKI(t, svHex(t, v.PublicKeys.DeviceSPKIDERHex))
	hostPriv := svPrivateECDSAKey(t, v.Scalars.HostStatic)
	devicePriv := svPrivateECDSAKey(t, v.Scalars.ClientStatic)
	th := svHex(t, v.Transcript.HashHex)
	serverMsg := svHex(t, v.Auth.ServerMessageHex)
	clientMsg := svHex(t, v.Auth.ClientMessageHex)
	if !bytes.Equal(serverMsg, append([]byte("WhaleSecureServerAuthV1\n"), th...)) ||
		!bytes.Equal(clientMsg, append([]byte("WhaleSecureClientAuthV1\n"), th...)) {
		t.Fatal("M_S/M_C domain labels do not match transcriptHash")
	}

	f2 := svHex(t, v.HandshakeFrames.Flight2SampleHex)
	if len(f2) != 199 {
		t.Fatalf("Flight 2 length = %d, want 199", len(f2))
	}
	if !bytes.Equal(f2[:6], []byte{'W', 'S', 'E', 'C', 0x01, 0x02}) {
		t.Fatalf("Flight 2 header = %x", f2[:6])
	}
	svHexEq(t, "Flight2 nonceS", f2[6:38], v.HandshakeInputs.NonceSHex)
	svHexEq(t, "Flight2 hostEphPoint", f2[38:103], v.PublicKeys.HostEphPointHex)
	if _, _, err := svValidateSEC1UncompressedP256(f2[38:103]); err != nil {
		t.Fatalf("Flight 2 hostEphPoint invalid: %v", err)
	}
	serverSig := f2[103:167]
	f2Confirm := f2[167:199]
	svHexEq(t, "Flight2 serverConfirm", f2Confirm, v.Auth.ServerConfirmHex)
	if !svECDSAVerifyRawSHA256(hostPub, serverMsg, serverSig) {
		t.Fatal("Flight 2 serverSig did not verify as 64B raw r||s ECDSA-SHA256(M_S)")
	}
	if ecdsa.VerifyASN1(hostPub, serverMsgDigest(serverMsg), serverSig) {
		t.Fatal("64B raw r||s signature must not be accepted as DER by VerifyASN1")
	}
	if svECDSAVerifyRawSHA256(devicePub, serverMsg, serverSig) {
		t.Fatal("serverSig must not verify under device static public key")
	}
	if svECDSAVerifyRawSHA256(hostPub, clientMsg, serverSig) {
		t.Fatal("serverSig must not verify against M_C")
	}
	wrongDomainMsg := append([]byte("WhaleSecureServerAuthV1"), th...)
	if svECDSAVerifyRawSHA256(hostPub, wrongDomainMsg, serverSig) {
		t.Fatal("serverSig must fail without the trailing LF in M_S domain separator")
	}
	if svECDSAVerifyRawSHA256(hostPub, serverMsg, make([]byte, 64)) {
		t.Fatal("all-zero r=0/s=0 signature must be rejected")
	}

	r, s, err := ecdsa.Sign(rand.Reader, hostPriv, serverMsgDigest(serverMsg))
	if err != nil {
		t.Fatalf("sign M_S with skHostStatic: %v", err)
	}
	freshServerSig := make([]byte, 64)
	r.FillBytes(freshServerSig[:32])
	s.FillBytes(freshServerSig[32:])
	if !svECDSAVerifyRawSHA256(hostPub, serverMsg, freshServerSig) {
		t.Fatal("freshly generated raw signature with skHostStatic failed verification")
	}

	f3 := svHex(t, v.HandshakeFrames.Flight3SampleHex)
	if len(f3) != 102 {
		t.Fatalf("Flight 3 length = %d, want 102", len(f3))
	}
	if !bytes.Equal(f3[:6], []byte{'W', 'S', 'E', 'C', 0x01, 0x03}) {
		t.Fatalf("Flight 3 header = %x", f3[:6])
	}
	clientSig := f3[6:70]
	clientConfirmField := f3[70:102]
	svHexEq(t, "Flight3 clientConfirm", clientConfirmField, v.Auth.ClientConfirmHex)
	if subtle.ConstantTimeCompare(clientConfirmField, svHex(t, v.Auth.ClientConfirmHex)) != 1 {
		t.Fatal("Flight 3 clientConfirm constant-time comparison failed")
	}
	if !svECDSAVerifyRawSHA256(devicePub, clientMsg, clientSig) {
		t.Fatal("Flight 3 clientSig did not verify as 64B raw r||s ECDSA-SHA256(M_C) under devicePubKey")
	}
	if svECDSAVerifyRawSHA256(hostPub, clientMsg, clientSig) {
		t.Fatal("clientSig must not verify under host static public key")
	}
	if svECDSAVerifyRawSHA256(devicePub, serverMsg, clientSig) {
		t.Fatal("clientSig must not verify against M_S")
	}

	highS := new(big.Int).Sub(devicePub.Curve.Params().N, new(big.Int).SetBytes(clientSig[32:]))
	highSSig := make([]byte, 64)
	copy(highSSig[:32], clientSig[:32])
	highS.FillBytes(highSSig[32:])
	if !svECDSAVerifyRawSHA256(devicePub, clientMsg, highSSig) {
		t.Fatal("high-S signature must be accepted per contract")
	}
	if freshClientSig := svECDSARawSign(t, devicePriv, clientMsg); !svECDSAVerifyRawSHA256(devicePub, clientMsg, freshClientSig) {
		t.Fatal("fresh skClientStatic signature failed verification")
	}

	badF3 := svHex(t, v.Negative.BadClientConfirmFlight3Hex)
	if len(badF3) != 102 || !bytes.Equal(badF3[:6], []byte{'W', 'S', 'E', 'C', 0x01, 0x03}) {
		t.Fatal("badClientConfirmFlight3Hex must be a well-formed 102B Flight 3 frame")
	}
	if !svECDSAVerifyRawSHA256(devicePub, clientMsg, badF3[6:70]) {
		t.Fatal("badClientConfirmFlight3Hex clientSig should still be valid to isolate confirm failure")
	}
	if subtle.ConstantTimeCompare(badF3[70:102], svHex(t, v.Auth.ClientConfirmHex)) == 1 {
		t.Fatal("badClientConfirmFlight3Hex confirm must not equal expected clientConfirm")
	}
}

func serverMsgDigest(msg []byte) []byte {
	d := sha256.Sum256(msg)
	return d[:]
}

func svNonceAndAAD(ivBase, sessionID []byte, directionByte byte, counter uint64) (nonce, aad []byte) {
	var ctrBE [8]byte
	binary.BigEndian.PutUint64(ctrBE[:], counter)
	counterBlock := make([]byte, 12)
	copy(counterBlock[4:], ctrBE[:])
	nonce = make([]byte, 12)
	for i := 0; i < 12; i++ {
		nonce[i] = ivBase[i] ^ counterBlock[i]
	}
	aad = make([]byte, 0, 17+len(sessionID)+1+8)
	aad = append(aad, []byte("WhaleSecureAADv1\n")...)
	var sidLen [2]byte
	binary.BigEndian.PutUint16(sidLen[:], uint16(len(sessionID)))
	aad = append(aad, sidLen[:]...)
	aad = append(aad, sessionID...)
	aad = append(aad, directionByte)
	aad = append(aad, ctrBE[:]...)
	return nonce, aad
}

func svNextExpectedCounter(expected, got uint64) (uint64, bool) {
	if expected == 0 || got != expected {
		return expected, false
	}
	return expected + 1, true
}

func TestSecureSessionVectorsAEAD(t *testing.T) {
	v := loadSecureVectors(t)
	if len(v.AEAD) < 4 {
		t.Fatalf("expected at least 4 AEAD vectors, got %d", len(v.AEAD))
	}
	sessionID := []byte(v.Transcript.SessionID)
	if len(sessionID) != 43 {
		t.Fatalf("sessionId UTF-8 length = %d, want 43", len(sessionID))
	}
	th := svHex(t, v.Transcript.HashHex)
	k := svDeriveKeys(t, svHex(t, v.ECDH.ZHex), svHex(t, v.HandshakeInputs.NonceCHex), svHex(t, v.HandshakeInputs.NonceSHex), th)

	expectedC2S := uint64(1)
	seenSequentialC2S := 0
	for _, tc := range v.AEAD {
		t.Run(tc.Name, func(t *testing.T) {
			var key, ivBase []byte
			switch tc.Direction {
			case "c2s":
				if tc.DirectionByte != 0x01 {
					t.Fatalf("c2s directionByte = %d, want 1", tc.DirectionByte)
				}
				key, ivBase = k.kC2S, k.ivC2S
			case "s2c":
				if tc.DirectionByte != 0x02 {
					t.Fatalf("s2c directionByte = %d, want 2", tc.DirectionByte)
				}
				key, ivBase = k.kS2C, k.ivS2C
			default:
				t.Fatalf("unknown direction %q", tc.Direction)
			}
			svHexEq(t, "keyHex (HKDF binding)", key, tc.KeyHex)
			svHexEq(t, "ivBaseHex (HKDF binding)", ivBase, tc.IVBaseHex)

			counter, err := strconv.ParseUint(tc.Counter, 10, 64)
			if err != nil || counter == 0 {
				t.Fatalf("invalid positive uint64 counter %q (err=%v)", tc.Counter, err)
			}
			var ctrBE [8]byte
			binary.BigEndian.PutUint64(ctrBE[:], counter)
			svHexEq(t, "counterHex16", ctrBE[:], tc.CounterHex16)

			nonce, aad := svNonceAndAAD(ivBase, sessionID, tc.DirectionByte, counter)
			svHexEq(t, "nonceHex", nonce, tc.NonceHex)
			svHexEq(t, "aadHex", aad, tc.AADHex)
			if !bytes.Equal(nonce[:4], ivBase[:4]) {
				t.Fatal("nonce first 4 bytes must equal IV base first 4 bytes")
			}

			jsonBytes := []byte(tc.JSONUTF8)
			if !utf8.Valid(jsonBytes) || !json.Valid(jsonBytes) {
				t.Fatal("vector jsonUtf8 must be valid UTF-8 JSON")
			}
			svHexEq(t, "jsonUtf8Hex", jsonBytes, tc.JSONUTF8Hex)
			plaintext := append([]byte{0x01}, jsonBytes...)
			svHexEq(t, "plaintextHex", plaintext, tc.PlaintextHex)

			block, err := aes.NewCipher(key)
			if err != nil {
				t.Fatalf("aes.NewCipher: %v", err)
			}
			gcm, err := cipher.NewGCM(block)
			if err != nil {
				t.Fatalf("cipher.NewGCM: %v", err)
			}
			sealed := gcm.Seal(nil, nonce, plaintext, aad)
			svHexEq(t, "bodyHex (Seal output)", sealed, tc.BodyHex)
			svHexEq(t, "ciphertextHex", sealed[:len(sealed)-16], tc.CiphertextHex)
			svHexEq(t, "tagHex", sealed[len(sealed)-16:], tc.TagHex)

			opened, err := gcm.Open(nil, nonce, svHex(t, tc.BodyHex), aad)
			if err != nil {
				t.Fatalf("Open bodyHex failed: %v", err)
			}
			if !bytes.Equal(opened, plaintext) || opened[0] != 0x01 || !bytes.Equal(opened[1:], jsonBytes) {
				t.Fatal("decrypted innerKind/payload mismatch")
			}

			frame := make([]byte, 0, 19+len(sealed))
			frame = append(frame, 'W', 'S', 'E', 'C', 0x01, 0x10, tc.DirectionByte)
			frame = append(frame, ctrBE[:]...)
			var bodyLenBE [4]byte
			binary.BigEndian.PutUint32(bodyLenBE[:], uint32(len(sealed)))
			frame = append(frame, bodyLenBE[:]...)
			frame = append(frame, sealed...)
			svHexEq(t, "frameHex", frame, tc.FrameHex)
			if uint32(len(frame)-19) != binary.BigEndian.Uint32(frame[15:19]) {
				t.Fatal("frame bodyLen header does not match body length")
			}

			badTag := append([]byte(nil), svHex(t, tc.BodyHex)...)
			badTag[len(badTag)-1] ^= 0x01
			if _, err := gcm.Open(nil, nonce, badTag, aad); err == nil {
				t.Fatal("Open accepted tampered tag")
			}
			_, otherDirAAD := svNonceAndAAD(ivBase, sessionID, tc.DirectionByte^0x03, counter)
			if _, err := gcm.Open(nil, nonce, svHex(t, tc.BodyHex), otherDirAAD); err == nil {
				t.Fatal("Open accepted tampered direction byte in AAD")
			}
			_, otherCounterAAD := svNonceAndAAD(ivBase, sessionID, tc.DirectionByte, counter+1)
			if _, err := gcm.Open(nil, nonce, svHex(t, tc.BodyHex), otherCounterAAD); err == nil {
				t.Fatal("Open accepted tampered counter in AAD")
			}
		})

		if tc.Direction == "c2s" && (tc.Counter == "1" || tc.Counter == "2") {
			next, ok := svNextExpectedCounter(expectedC2S, mustCounter(t, tc.Counter))
			if !ok {
				t.Fatalf("sequential C2S counter %s rejected at expected %d", tc.Counter, expectedC2S)
			}
			expectedC2S = next
			seenSequentialC2S++
		}
	}
	if seenSequentialC2S != 2 || expectedC2S != 3 {
		t.Fatalf("sequential C2S check state = (%d, %d), want 2 records advancing to counter 3", seenSequentialC2S, expectedC2S)
	}
	if next, ok := svNextExpectedCounter(expectedC2S, 42); ok || next != expectedC2S {
		t.Fatal("out-of-order counter 42 must be rejected without advancing expected counter")
	}
	if next, ok := svNextExpectedCounter(expectedC2S, 1); ok || next != expectedC2S {
		t.Fatal("replayed counter 1 must be rejected without advancing expected counter")
	}
}

func mustCounter(t *testing.T, s string) uint64 {
	t.Helper()
	n, err := strconv.ParseUint(s, 10, 64)
	if err != nil {
		t.Fatalf("ParseUint(%q): %v", s, err)
	}
	return n
}
