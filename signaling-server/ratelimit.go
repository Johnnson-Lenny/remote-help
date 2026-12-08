package main

import (
	"sync"
	"time"
)

// limiter is a simple token-bucket rate limiter keyed by client IP.
// It is intentionally dependency-free and self-cleaning: buckets that have
// been idle for a long time are dropped by the janitor.
type limiter struct {
	mu      sync.Mutex
	rate    float64 // tokens per second
	burst   float64
	buckets map[string]*bucket
}

type bucket struct {
	tokens float64
	last   time.Time
}

func newLimiter(ratePerSec, burst float64) *limiter {
	return &limiter{
		rate:    ratePerSec,
		burst:   burst,
		buckets: make(map[string]*bucket),
	}
}

// allow consumes one token for key, refilling the bucket first.
func (l *limiter) allow(key string) bool {
	now := time.Now()
	l.mu.Lock()
	defer l.mu.Unlock()
	b, ok := l.buckets[key]
	if !ok {
		b = &bucket{tokens: l.burst, last: now}
		l.buckets[key] = b
	}
	b.tokens += now.Sub(b.last).Seconds() * l.rate
	if b.tokens > l.burst {
		b.tokens = l.burst
	}
	b.last = now
	if b.tokens < 1 {
		return false
	}
	b.tokens--
	return true
}

// sweep removes buckets idle for longer than idle so the map cannot grow
// without bound. Called from the hub janitor.
func (l *limiter) sweep(idle time.Duration) {
	cutoff := time.Now().Add(-idle)
	l.mu.Lock()
	defer l.mu.Unlock()
	for k, b := range l.buckets {
		if b.last.Before(cutoff) {
			delete(l.buckets, k)
		}
	}
}
