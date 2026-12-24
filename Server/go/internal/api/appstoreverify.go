package api

import (
	"container/list"
	"crypto"
	"crypto/ecdsa"
	"crypto/rsa"
	"crypto/sha256"
	"crypto/sha512"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"math/big"
	"net/http"
	"strings"
	"sync"
	"time"
)

const (
	certificateClockSkew = 300
	maxChainCertificates = 3
	maxJWSHeaderBytes    = 16 << 10 // CE-02: reject oversized x5c headers before decoding
	chainCacheCapacity   = 256
)

var allowedJWSAlgorithms = map[string]bool{"ES256": true, "ES384": true, "RS256": true}

func badSignature() *APIError { return apiError(http.StatusUnauthorized, "bad_signature") }

type cachedVerifiedChain struct {
	key                 [32]byte
	leaf                *x509.Certificate
	alg                 string
	notBefore, notAfter time.Time
}

type chainLRUCache struct {
	mu    sync.Mutex
	cap   int
	order *list.List
	items map[[32]byte]*list.Element
}

var verifiedChainCache = &chainLRUCache{cap: chainCacheCapacity, order: list.New(), items: make(map[[32]byte]*list.Element, chainCacheCapacity)}

func (c *chainLRUCache) get(key [32]byte) (cachedVerifiedChain, bool) {
	c.mu.Lock()
	defer c.mu.Unlock()
	elem, ok := c.items[key]
	if !ok {
		return cachedVerifiedChain{}, false
	}
	c.order.MoveToFront(elem)
	return elem.Value.(cachedVerifiedChain), true
}

func (c *chainLRUCache) put(entry cachedVerifiedChain) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if elem, ok := c.items[entry.key]; ok {
		elem.Value = entry
		c.order.MoveToFront(elem)
		return
	}
	c.items[entry.key] = c.order.PushFront(entry)
	if c.order.Len() > c.cap {
		if oldest := c.order.Back(); oldest != nil {
			c.order.Remove(oldest)
			delete(c.items, oldest.Value.(cachedVerifiedChain).key)
		}
	}
}

func (c *chainLRUCache) delete(key [32]byte) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if elem, ok := c.items[key]; ok {
		c.order.Remove(elem)
		delete(c.items, key)
	}
}

func chainCacheKey(headerSegment string, roots []*x509.Certificate) [32]byte {
	h := sha256.New()
	_, _ = h.Write([]byte(headerSegment))
	_, _ = h.Write([]byte{0})
	for _, r := range roots {
		_, _ = h.Write(r.Raw)
		_, _ = h.Write([]byte{0})
	}
	var sum [32]byte
	copy(sum[:], h.Sum(nil))
	return sum
}

func appleTrustAnchors(roots []string) []*x509.Certificate {
	out := make([]*x509.Certificate, 0, len(roots))
	for _, encoded := range roots {
		if der, err := base64.StdEncoding.DecodeString(encoded); err == nil {
			if cert, err := x509.ParseCertificate(der); err == nil {
				out = append(out, cert)
			}
		}
	}
	return out
}

func decodeCertificateChain(x5c []any) ([]*x509.Certificate, error) {
	if len(x5c) > maxChainCertificates {
		return nil, badSignature()
	}
	chain := make([]*x509.Certificate, 0, len(x5c))
	for _, item := range x5c {
		encoded, ok := item.(string)
		if !ok {
			return nil, badSignature()
		}
		der, err := base64.StdEncoding.DecodeString(encoded)
		if err != nil {
			if der, err = base64.RawStdEncoding.DecodeString(encoded); err != nil {
				return nil, badSignature()
			}
		}
		cert, err := x509.ParseCertificate(der)
		if err != nil {
			return nil, badSignature()
		}
		chain = append(chain, cert)
	}
	return chain, nil
}

// isValidCAIssuer checks BasicConstraintsValid, IsCA, and KeyUsageCertSign (GO-09).
func isValidCAIssuer(cert *x509.Certificate) bool {
	return cert != nil && cert.BasicConstraintsValid && cert.IsCA && (cert.KeyUsage&x509.KeyUsageCertSign != 0)
}

func verifyCertificateChain(chain, roots []*x509.Certificate, now time.Time) (*x509.Certificate, error) {
	leaf, _, _, err := verifyCertificateChainWindow(chain, roots, now)
	return leaf, err
}

func verifyCertificateChainWindow(chain, roots []*x509.Certificate, now time.Time) (*x509.Certificate, time.Time, time.Time, error) {
	if len(chain) == 0 {
		return nil, time.Time{}, time.Time{}, badSignature()
	}
	skew := time.Duration(certificateClockSkew) * time.Second
	notBefore, notAfter := chain[0].NotBefore, chain[0].NotAfter
	for _, c := range chain {
		if now.Add(skew).Before(c.NotBefore) || now.Add(-skew).After(c.NotAfter) {
			return nil, time.Time{}, time.Time{}, badSignature()
		}
		if c.NotBefore.After(notBefore) {
			notBefore = c.NotBefore
		}
		if c.NotAfter.Before(notAfter) {
			notAfter = c.NotAfter
		}
	}
	for i := 0; i < len(chain)-1; i++ {
		if !isValidCAIssuer(chain[i+1]) || chain[i].CheckSignatureFrom(chain[i+1]) != nil {
			return nil, time.Time{}, time.Time{}, badSignature()
		}
	}
	top := chain[len(chain)-1]
	for _, root := range roots {
		if top.Equal(root) {
			if len(chain) == 1 || isValidCAIssuer(top) {
				return chain[0], notBefore, notAfter, nil
			}
			continue
		}
		if isValidCAIssuer(root) && top.CheckSignatureFrom(root) == nil {
			return chain[0], notBefore, notAfter, nil
		}
	}
	return nil, time.Time{}, time.Time{}, badSignature()
}

func verifyJWSSignature(leaf *x509.Certificate, signingInput string, sig []byte, alg string) bool {
	data := []byte(signingInput)
	switch alg {
	case "RS256":
		pub, ok := leaf.PublicKey.(*rsa.PublicKey)
		if !ok {
			return false
		}
		d := sha256.Sum256(data)
		return rsa.VerifyPKCS1v15(pub, crypto.SHA256, d[:], sig) == nil
	case "ES256":
		d := sha256.Sum256(data)
		return verifyECDSARaw(leaf, d[:], sig, 32)
	case "ES384":
		d := sha512.Sum384(data)
		return verifyECDSARaw(leaf, d[:], sig, 48)
	default:
		return false
	}
}

func verifyECDSARaw(leaf *x509.Certificate, digest, sig []byte, size int) bool {
	pub, ok := leaf.PublicKey.(*ecdsa.PublicKey)
	return ok && len(sig) == size*2 && ecdsa.Verify(pub, digest, new(big.Int).SetBytes(sig[:size]), new(big.Int).SetBytes(sig[size:]))
}

func verifySignedPayload(jws string, roots []*x509.Certificate) (map[string]any, error) {
	firstDot := strings.IndexByte(jws, '.')
	if firstDot <= 0 {
		return nil, apiError(http.StatusBadRequest, "malformed_jws")
	}
	rest := jws[firstDot+1:]
	secondRel := strings.IndexByte(rest, '.')
	if secondRel <= 0 || strings.IndexByte(rest[secondRel+1:], '.') >= 0 {
		return nil, apiError(http.StatusBadRequest, "malformed_jws")
	}
	headerPart, claimsPart, sigPart, signingInput := jws[:firstDot], rest[:secondRel], rest[secondRel+1:], jws[:firstDot+1+secondRel]
	if len(headerPart) > maxJWSHeaderBytes {
		return nil, badSignature()
	}

	now, skew := time.Now(), time.Duration(certificateClockSkew)*time.Second
	cacheKey := chainCacheKey(headerPart, roots)
	var leaf *x509.Certificate
	var alg string
	if cached, ok := verifiedChainCache.get(cacheKey); ok {
		if !now.Add(skew).Before(cached.notBefore) && !now.Add(-skew).After(cached.notAfter) {
			leaf, alg = cached.leaf, cached.alg
		} else {
			verifiedChainCache.delete(cacheKey)
		}
	}
	if leaf == nil {
		hb, err := decodeBase64URL(headerPart)
		var header map[string]any
		if err != nil || json.Unmarshal(hb, &header) != nil {
			return nil, apiError(http.StatusBadRequest, "malformed_jws")
		}
		x5c, _ := header["x5c"].([]any)
		alg, _ = header["alg"].(string)
		if len(x5c) == 0 || !allowedJWSAlgorithms[alg] {
			return nil, badSignature()
		}
		chain, err := decodeCertificateChain(x5c)
		if err != nil {
			return nil, err
		}
		var nb, na time.Time
		if leaf, nb, na, err = verifyCertificateChainWindow(chain, roots, now); err != nil {
			return nil, err
		}
		verifiedChainCache.put(cachedVerifiedChain{key: cacheKey, leaf: leaf, alg: alg, notBefore: nb, notAfter: na})
	}

	sig, err := decodeBase64URL(sigPart)
	if err != nil {
		return nil, apiError(http.StatusBadRequest, "malformed_jws")
	}
	if !verifyJWSSignature(leaf, signingInput, sig, alg) {
		return nil, badSignature()
	}
	cb, err := decodeBase64URL(claimsPart)
	var claims map[string]any
	if err != nil || json.Unmarshal(cb, &claims) != nil {
		return nil, apiError(http.StatusBadRequest, "malformed_jws")
	}
	return claims, nil
}
