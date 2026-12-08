// Package main implements the remote-help signaling relay.
//
// Design constraints (see docs/SECURITY.md):
//   - The server is zero-knowledge: it never learns the "security code"
//     shared between family devices. All envelopes carry an HMAC computed
//     by the sender, which only the *peer device* can verify.
//   - Rooms are ephemeral, in-memory only, and expire automatically.
//   - No accounts, no database, no telemetry. Logging is off by default.
package main

import (
	"os"
	"strconv"
	"time"
)

// Config holds runtime settings. Every field has a safe default and can be
// overridden with an environment variable (see the field comment).
type Config struct {
	// Listen address. RH_LISTEN, default ":8080".
	Listen string
	// RoomIdleTTL: a room with no activity for this long is removed.
	// RH_ROOM_TTL, default 10m.
	RoomIdleTTL time.Duration
	// RoomHardTTL: absolute maximum room lifetime regardless of activity.
	// RH_ROOM_HARD_TTL, default 30m.
	RoomHardTTL time.Duration
	// MaxRooms: maximum concurrent rooms. RH_MAX_ROOMS, default 500.
	MaxRooms int
	// BodyLimit: maximum accepted request body size in bytes.
	// RH_BODY_LIMIT, default 65536.
	BodyLimit int64
	// MaxFail: failed join attempts (rejected by the elder device because of
	// a wrong security code) before the room is destroyed. RH_MAX_FAIL,
	// default 3.
	MaxFail int
	// ClockSkew: how far in the past/future an envelope timestamp may be.
	// Replay window. RH_CLOCK_SKEW, default 2m.
	ClockSkew time.Duration
	// TrustProxy: use X-Forwarded-For for rate limiting (set to 1 when running
	// behind a reverse proxy such as Caddy or nginx). RH_TRUST_PROXY.
	TrustProxy bool
	// Log: minimal request logging for debugging. Off by default for privacy.
	// RH_LOG=1.
	Log bool
}

// loadConfig builds a Config from environment variables with defaults.
func loadConfig() Config {
	return Config{
		Listen:      envStr("RH_LISTEN", ":8080"),
		RoomIdleTTL: envDur("RH_ROOM_TTL", 10*time.Minute),
		RoomHardTTL: envDur("RH_ROOM_HARD_TTL", 30*time.Minute),
		MaxRooms:    envInt("RH_MAX_ROOMS", 500),
		BodyLimit:   int64(envInt("RH_BODY_LIMIT", 64*1024)),
		MaxFail:     envInt("RH_MAX_FAIL", 3),
		ClockSkew:   envDur("RH_CLOCK_SKEW", 2*time.Minute),
		TrustProxy:  envBool("RH_TRUST_PROXY", false),
		Log:         envBool("RH_LOG", false),
	}
}

func envStr(key, def string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return def
}

func envDur(key string, def time.Duration) time.Duration {
	if v := os.Getenv(key); v != "" {
		if d, err := time.ParseDuration(v); err == nil {
			return d
		}
	}
	return def
}

func envInt(key string, def int) int {
	if v := os.Getenv(key); v != "" {
		if n, err := strconv.Atoi(v); err == nil && n > 0 {
			return n
		}
	}
	return def
}

func envBool(key string, def bool) bool {
	if v := os.Getenv(key); v != "" {
		if b, err := strconv.ParseBool(v); err == nil {
			return b
		}
	}
	return def
}
