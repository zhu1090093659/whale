// Package obs writes structured one-line JSON logs.
package obs

import (
	"encoding/json"
	"fmt"
	"io"
	"strings"
	"sync"
)

type Logger struct {
	out, err io.Writer
	mu       sync.Mutex
}

func New(out, err io.Writer) *Logger { return &Logger{out: out, err: err} }

func (l *Logger) Info(message string, kv ...any)  { l.write(l.out, "info", message, kv) }
func (l *Logger) Warn(message string, kv ...any)  { l.write(l.err, "warn", message, kv) }
func (l *Logger) Error(message string, kv ...any) { l.write(l.err, "error", message, kv) }

func (l *Logger) write(w io.Writer, level, message string, kv []any) {
	var line strings.Builder
	line.WriteString("{\"level\":" + quote(level) + ",\"message\":" + quote(message))
	for i := 0; i+1 < len(kv); i += 2 {
		val, err := json.Marshal(kv[i+1])
		if err != nil {
			val = []byte(quote(fmt.Sprint(kv[i+1])))
		}
		line.WriteString("," + quote(fmt.Sprint(kv[i])) + ":")
		line.Write(val)
	}
	line.WriteString("}\n")
	l.mu.Lock()
	defer l.mu.Unlock()
	_, _ = io.WriteString(w, line.String())
}

func quote(text string) string {
	if encoded, err := json.Marshal(text); err == nil {
		return string(encoded)
	}
	return "\"\""
}
