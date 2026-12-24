package relay

import (
	"sync"
	"time"
)

const (
	utcDaySeconds       = 24 * 60 * 60
	quotaSweepThreshold = 1024
)

type quotaEntry struct {
	streams, dailyBytes, used, day int64
}

type quotaLedger struct {
	mu      sync.Mutex
	now     func() time.Time
	entries map[string]*quotaEntry
}

func newQuotaLedger(now func() time.Time) *quotaLedger {
	return &quotaLedger{now: now, entries: map[string]*quotaEntry{}}
}

func (l *quotaLedger) utcDay() int64 { return l.now().UTC().Unix() / utcDaySeconds }

func (l *quotaLedger) rolled(id string) *quotaEntry {
	e := l.entries[id]
	if e == nil {
		return nil
	}
	if day := l.utcDay(); day > e.day {
		e.day, e.used = day, 0
	}
	return e
}

func (l *quotaLedger) set(id string, quota LeaseQuota) {
	l.mu.Lock()
	defer l.mu.Unlock()
	e := l.rolled(id)
	if e == nil {
		e = &quotaEntry{day: l.utcDay()}
		l.entries[id] = e
	}
	e.streams, e.dailyBytes = quota.StreamLimit, quota.DailyBytes
	l.pruneStaleLocked(l.utcDay())
}

func (l *quotaLedger) remove(id string) {
	l.mu.Lock()
	defer l.mu.Unlock()
	delete(l.entries, id)
}

// pruneStaleLocked evicts entries inactive > 1 UTC day when map exceeds threshold (CE-20).
func (l *quotaLedger) pruneStaleLocked(today int64) {
	if len(l.entries) <= quotaSweepThreshold {
		return
	}
	for id, e := range l.entries {
		if today-e.day > 1 {
			delete(l.entries, id)
		}
	}
}

func (l *quotaLedger) admit(id string, active, legacyLimit int) error {
	l.mu.Lock()
	defer l.mu.Unlock()
	e := l.rolled(id)
	if e == nil || e.streams <= 0 {
		if active >= legacyLimit {
			return errStreamLimit
		}
		return nil
	}
	if int64(active) >= e.streams || (e.dailyBytes > 0 && e.used >= e.dailyBytes) {
		return errQuotaExceeded
	}
	return nil
}

func (l *quotaLedger) record(id string, written int) {
	if written <= 0 {
		return
	}
	l.mu.Lock()
	defer l.mu.Unlock()
	if e := l.rolled(id); e != nil && e.dailyBytes > 0 {
		e.used += int64(written)
	}
}

func (l *quotaLedger) snapshot(id string) (streams, dailyBytes, used int64) {
	l.mu.Lock()
	defer l.mu.Unlock()
	if e := l.rolled(id); e != nil {
		return e.streams, e.dailyBytes, e.used
	}
	return 0, 0, 0
}
