package api

import (
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"runtime"
	"strings"
	"testing"
	"unicode/utf16"
)

func jsonBody(filler string, unitWidth, units int) string {
	return "{\"pad\":\"" + strings.Repeat(filler, (units-10)/unitWidth) + "\"}"
}

func BenchmarkReadJSON(b *testing.B) {
	for _, sc := range []struct {
		name, body string
		wantCode   int
	}{
		{"ok200k", jsonBody("a", 1, 200*1024), 0},
		{"over256k", jsonBody("中", 1, maxBodyBytes+1), http.StatusRequestEntityTooLarge},
		{"huge4m", jsonBody("a", 1, 4<<20), http.StatusRequestEntityTooLarge},
	} {
		b.Run(sc.name, func(b *testing.B) {
			b.SetBytes(int64(len(sc.body)))
			b.ReportAllocs()
			b.ResetTimer()
			for i := 0; i < b.N; i++ {
				status := 0
				if _, err := ReadJSON(httptest.NewRequest(http.MethodPost, "/", strings.NewReader(sc.body))); err != nil {
					var apiErr *APIError
					if errors.As(err, &apiErr) {
						status = apiErr.Status
					}
				}
				if status != sc.wantCode {
					b.Fatalf("%s: status=%d want=%d", sc.name, status, sc.wantCode)
				}
			}
		})
	}
}

func referenceUTF16Units(v string) int { return len(utf16.Encode([]rune(v))) }

func readJSONBody(t *testing.T, body string) (map[string]any, error) {
	t.Helper()
	return ReadJSON(httptest.NewRequest(http.MethodPost, "/", strings.NewReader(body)))
}

func expectAPIError(t *testing.T, err error, wantStatus int, wantCode, label string) {
	t.Helper()
	var apiErr *APIError
	if !errors.As(err, &apiErr) || apiErr.Status != wantStatus || apiErr.Code != wantCode {
		t.Fatalf("%s: got %v, want %d %s", label, err, wantStatus, wantCode)
	}
}

func TestReadJSONUTF16LengthBoundary(t *testing.T) {
	for _, c := range []struct {
		name, filler string
		w            int
	}{{"ascii", "a", 1}, {"chinese", "中", 1}, {"astral-emoji", "😀", 2}, {"lone-0xff", "\xff", 1}} {
		t.Run(c.name, func(t *testing.T) {
			exact := jsonBody(c.filler, c.w, maxBodyBytes)
			if referenceUTF16Units(exact) != maxBodyBytes {
				t.Fatalf("bad exact fixture")
			}
			if _, err := readJSONBody(t, exact); err != nil {
				t.Fatalf("exact boundary rejected: %v", err)
			}
			over := jsonBody(c.filler, c.w, maxBodyBytes+c.w)
			if referenceUTF16Units(over) <= maxBodyBytes {
				t.Fatalf("bad over fixture")
			}
			_, err := readJSONBody(t, over)
			expectAPIError(t, err, http.StatusRequestEntityTooLarge, "payload_too_large", "over")
		})
	}
}

func TestReadJSONBodyShapeAndParseErrors(t *testing.T) {
	for _, body := range []string{"null", "[]", "[1,2,3]"} {
		if obj, err := readJSONBody(t, body); err != nil || len(obj) != 0 {
			t.Fatalf("%q: obj=%v err=%v", body, obj, err)
		}
	}
	_, err := readJSONBody(t, "{\"pad\":")
	expectAPIError(t, err, http.StatusBadRequest, "invalid_json", "truncated")
	_, err = readJSONBody(t, jsonBody("a", 1, 4<<20))
	expectAPIError(t, err, http.StatusRequestEntityTooLarge, "payload_too_large", "4MiB")
}

func TestReadJSONOversizedBodyAllocatesNoUTF16Slices(t *testing.T) {
	body := jsonBody("a", 1, 4<<20)
	got := testing.AllocsPerRun(5, func() { _, _ = ReadJSON(httptest.NewRequest(http.MethodPost, "/", strings.NewReader(body))) })
	legacy := testing.AllocsPerRun(5, func() {
		p, _ := io.ReadAll(io.LimitReader(httptest.NewRequest(http.MethodPost, "/", strings.NewReader(body)).Body, maxBodyReadBytes))
		_ = utf16.Encode([]rune(string(p)))
	})
	if got >= legacy {
		t.Fatalf("allocs=%v >= legacy=%v", got, legacy)
	}
	var before, after runtime.MemStats
	runtime.GC()
	runtime.ReadMemStats(&before)
	_, _ = readJSONBody(t, body)
	runtime.ReadMemStats(&after)
	t.Logf("4 MiB reject alloc=%dB allocs=%v legacy=%v", after.TotalAlloc-before.TotalAlloc, got, legacy)
}
