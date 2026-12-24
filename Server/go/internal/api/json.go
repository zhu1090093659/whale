package api

import (
	"bytes"
	"encoding/binary"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"sync"
	"unicode/utf8"

	"dsh/accountservice/internal/netutil"
	"dsh/accountservice/internal/obs"
)

const (
	maxBodyBytes       = 256 * 1024
	maxBodyReadBytes   = 3*maxBodyBytes + 1 // GO-10: max 3 UTF-8 bytes per UTF-16 code unit
	readJSONChunkBytes = 32 * 1024
)

var (
	jsonChunkPool = sync.Pool{New: func() any { b := make([]byte, readJSONChunkBytes); return &b }}
	jsonBodyPool  = sync.Pool{New: func() any { return new(bytes.Buffer) }}
)

// utf16Counter streams UTF-16 code unit counting with 8-byte ASCII & BMP fast paths.
type utf16Counter struct {
	units, limit int
	carry        [utf8.UTFMax]byte
	carryLen     int
}

func (c *utf16Counter) feed(data []byte) bool {
	if c.carryLen > 0 && len(data) > 0 {
		origCarry := c.carryLen
		take := min(len(data), utf8.UTFMax)
		var comb [2 * utf8.UTFMax]byte
		copy(comb[:origCarry], c.carry[:origCarry])
		copy(comb[origCarry:], data[:take])
		combLen, pos := origCarry+take, 0
		for pos < origCarry {
			if combLen-pos < utf8.UTFMax && !utf8.FullRune(comb[pos:combLen]) {
				c.carryLen = combLen - pos
				copy(c.carry[:c.carryLen], comb[pos:combLen])
				return false
			}
			r, size := utf8.DecodeRune(comb[pos:combLen])
			pos += size
			if r > 0xFFFF {
				c.units += 2
			} else {
				c.units++
			}
			if c.units > c.limit {
				return true
			}
		}
		c.carryLen = 0
		data = data[pos-origCarry:]
	}
	for i, n := 0, len(data); i < n; {
		for i+8 <= n && (binary.LittleEndian.Uint64(data[i:])&0x8080808080808080) == 0 {
			i += 8
			c.units += 8
			if c.units > c.limit {
				return true
			}
		}
		for i < n && data[i] < utf8.RuneSelf {
			i++
			c.units++
			if c.units > c.limit {
				return true
			}
		}
		if i >= n {
			break
		}
		b0 := data[i]
		if b0 >= 0xE1 && b0 <= 0xEF && b0 != 0xED && i+3 <= n && (data[i+1]&0xC0) == 0x80 && (data[i+2]&0xC0) == 0x80 {
			i += 3
			c.units++
			if c.units > c.limit {
				return true
			}
			continue
		}
		if b0 >= 0xC2 && b0 <= 0xDF && i+2 <= n && (data[i+1]&0xC0) == 0x80 {
			i += 2
			c.units++
			if c.units > c.limit {
				return true
			}
			continue
		}
		if n-i < utf8.UTFMax && !utf8.FullRune(data[i:]) {
			c.carryLen = n - i
			copy(c.carry[:c.carryLen], data[i:])
			break
		}
		r, size := utf8.DecodeRune(data[i:])
		i += size
		if r > 0xFFFF {
			c.units += 2
		} else {
			c.units++
		}
		if c.units > c.limit {
			return true
		}
	}
	return false
}

func (c *utf16Counter) finish() bool {
	for i := 0; i < c.carryLen; {
		r, size := utf8.DecodeRune(c.carry[i:c.carryLen])
		i += size
		if r > 0xFFFF {
			c.units += 2
		} else {
			c.units++
		}
		if c.units > c.limit {
			return true
		}
	}
	c.carryLen = 0
	return false
}

func utf16UnitsExceed(value []byte, limit int) bool {
	c := utf16Counter{limit: limit}
	return c.feed(value) || c.finish()
}

type APIError struct {
	Status int
	Code   string
}

func (e *APIError) Error() string                 { return e.Code }
func apiError(status int, code string) *APIError  { return &APIError{Status: status, Code: code} }
func errorBody(code string) netutil.ErrorResponse { return netutil.ErrorResponse{Error: code} }

func WriteJSON(w http.ResponseWriter, status int, body any) { netutil.WriteJSON(w, status, body) }
func WriteJSONWithHeaders(w http.ResponseWriter, status int, body any, headers map[string]string) {
	netutil.WriteJSONHeaders(w, status, body, headers)
}

func WriteEmpty(w http.ResponseWriter) {
	w.Header().Set("cache-control", "no-store")
	w.WriteHeader(http.StatusNoContent)
}

func ReadJSON(r *http.Request) (map[string]any, error) {
	chunkPtr := jsonChunkPool.Get().(*[]byte)
	chunk := *chunkPtr
	defer jsonChunkPool.Put(chunkPtr)

	buf := jsonBodyPool.Get().(*bytes.Buffer)
	buf.Reset()
	defer func() {
		if buf.Cap() <= 2*maxBodyReadBytes {
			buf.Reset()
			jsonBodyPool.Put(buf)
		}
	}()

	counter := utf16Counter{limit: maxBodyBytes}
	counting, totalBytes := false, 0
	for {
		n, err := r.Body.Read(chunk)
		if n > 0 {
			totalBytes += n
			if totalBytes > maxBodyReadBytes {
				return nil, apiError(http.StatusRequestEntityTooLarge, "payload_too_large")
			}
			if !counting {
				if totalBytes > maxBodyBytes {
					counting = true
					if counter.feed(buf.Bytes()) || counter.feed(chunk[:n]) {
						return nil, apiError(http.StatusRequestEntityTooLarge, "payload_too_large")
					}
				}
			} else if counter.feed(chunk[:n]) {
				return nil, apiError(http.StatusRequestEntityTooLarge, "payload_too_large")
			}
			_, _ = buf.Write(chunk[:n])
		}
		if err != nil {
			if errors.Is(err, io.EOF) {
				break
			}
			return nil, apiError(http.StatusBadRequest, "invalid_json")
		}
	}
	if counting && counter.finish() {
		return nil, apiError(http.StatusRequestEntityTooLarge, "payload_too_large")
	}
	var decoded any
	if err := json.Unmarshal(buf.Bytes(), &decoded); err != nil {
		return nil, apiError(http.StatusBadRequest, "invalid_json")
	}
	if obj, ok := decoded.(map[string]any); ok {
		return obj, nil
	}
	return map[string]any{}, nil
}

func WriteError(w http.ResponseWriter, log *obs.Logger, err error) {
	var apiErr *APIError
	if errors.As(err, &apiErr) {
		WriteJSON(w, apiErr.Status, errorBody(apiErr.Code))
		return
	}
	if log != nil {
		log.Error("request failed", "detail", err.Error())
	}
	WriteJSON(w, http.StatusInternalServerError, errorBody("internal"))
}

func fieldString(body map[string]any, key string) (string, bool) {
	if body == nil {
		return "", false
	}
	text, ok := body[key].(string)
	return text, ok
}

func optionalString(value any) *string {
	if text, ok := value.(string); ok {
		return &text
	}
	return nil
}
