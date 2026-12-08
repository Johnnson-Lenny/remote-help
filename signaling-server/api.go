package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"net"
	"net/http"
	"strings"
	"time"
)

const apiPrefix = "/api/v1"

// envelope is the wire format every signaling POST uses. Body is an opaque
// JSON string produced by the sender; Auth is an HMAC over it that only the
// receiving device can verify (the server never sees the security code).
type envelope struct {
	TS   int64  `json:"ts"`
	Body string `json:"body"`
	Auth string `json:"auth"`
}

// apiServer wires the hub to HTTP.
type apiServer struct {
	hub      *hub
	cfg      *Config
	createLm *limiter // per-IP limiter for room creation
	postLm   *limiter // per-IP limiter for all other POSTs
}

func newAPIServer(h *hub, cfg *Config) *apiServer {
	// Room creation: 5 burst, then one room per 10 seconds per IP.
	// Other POSTs: 20 burst, then two per second per IP.
	return &apiServer{
		hub:      h,
		cfg:      cfg,
		createLm: newLimiter(0.1, 5),
		postLm:   newLimiter(2, 20),
	}
}

func (s *apiServer) routes() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, _ *http.Request) {
		w.Write([]byte("ok\n"))
	})
	mux.HandleFunc("POST "+apiPrefix+"/rooms", s.handleCreate)
	mux.HandleFunc("POST "+apiPrefix+"/rooms/{code}/join", s.handleJoin)
	mux.HandleFunc("POST "+apiPrefix+"/rooms/{code}/answer", s.handleAnswer)
	mux.HandleFunc("POST "+apiPrefix+"/rooms/{code}/reject", s.handleReject)
	mux.HandleFunc("POST "+apiPrefix+"/rooms/{code}/end", s.handleEnd)
	mux.HandleFunc("GET "+apiPrefix+"/rooms/{code}/events", s.handleEvents)
	return s.withCommon(mux)
}

// ---- middleware-ish helpers ----

func (s *apiServer) withCommon(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if s.cfg.BodyLimit > 0 {
			r.Body = http.MaxBytesReader(w, r.Body, s.cfg.BodyLimit)
		}
		w.Header().Set("Content-Type", "application/json")
		w.Header().Set("X-Content-Type-Options", "nosniff")
		w.Header().Set("Cache-Control", "no-store")
		if s.cfg.Log {
			log.Printf("%s %s from %s", r.Method, r.URL.Path, clientIP(r, s.cfg.TrustProxy))
		}
		next.ServeHTTP(w, r)
	})
}

// clientIP extracts the rate-limiting key. With TrustProxy enabled the
// right-most X-Forwarded-For entry added by our own reverse proxy is used;
// without it we use the socket address (proxy itself gets one bucket).
func clientIP(r *http.Request, trustProxy bool) string {
	if trustProxy {
		if xff := r.Header.Get("X-Forwarded-For"); xff != "" {
			parts := strings.Split(xff, ",")
			ip := strings.TrimSpace(parts[len(parts)-1])
			if net.ParseIP(ip) != nil {
				return ip
			}
		}
	}
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		return r.RemoteAddr
	}
	return host
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.WriteHeader(status)
	json.NewEncoder(w).Encode(v)
}

func writeError(w http.ResponseWriter, status int, msg string) {
	writeJSON(w, status, map[string]string{"error": msg})
}

// errorStatus maps hub errors to HTTP status codes.
func errorStatus(err error) (int, string) {
	switch {
	case errors.Is(err, errRoomNotFound):
		return http.StatusNotFound, "connection code invalid or expired"
	case errors.Is(err, errRoomExists):
		return http.StatusConflict, "room already exists"
	case errors.Is(err, errRoomFull):
		return http.StatusServiceUnavailable, "server busy, try again later"
	case errors.Is(err, errHelperJoined):
		return http.StatusConflict, "a helper already joined this room"
	case errors.Is(err, errNoHelper):
		return http.StatusConflict, "helper has not joined"
	case errors.Is(err, errBadToken):
		return http.StatusForbidden, "invalid token"
	}
	return http.StatusInternalServerError, "internal error"
}

// codeFromPath validates and extracts the 6-digit room code.
func codeFromPath(r *http.Request) (string, bool) {
	code := r.PathValue("code")
	if len(code) != 6 {
		return "", false
	}
	for _, c := range code {
		if c < '0' || c > '9' {
			return "", false
		}
	}
	return code, true
}

// decodeEnvelope reads a POST body and enforces the replay window.
func (s *apiServer) decodeEnvelope(w http.ResponseWriter, r *http.Request) (*envelope, bool) {
	ip := clientIP(r, s.cfg.TrustProxy)
	if !s.postLm.allow(ip) {
		writeError(w, http.StatusTooManyRequests, "rate limit exceeded")
		return nil, false
	}
	var env envelope
	if err := json.NewDecoder(r.Body).Decode(&env); err != nil {
		writeError(w, http.StatusBadRequest, "invalid JSON")
		return nil, false
	}
	now := time.Now().Unix()
	delta := now - env.TS
	if delta < 0 {
		delta = -delta
	}
	if delta > int64(s.cfg.ClockSkew.Seconds()) {
		writeError(w, http.StatusBadRequest, "timestamp out of range")
		return nil, false
	}
	return &env, true
}

// ---- handlers ----

// handleCreate: the elder device registers a room for its 6-digit code.
func (s *apiServer) handleCreate(w http.ResponseWriter, r *http.Request) {
	ip := clientIP(r, s.cfg.TrustProxy)
	if !s.createLm.allow(ip) {
		writeError(w, http.StatusTooManyRequests, "rate limit exceeded")
		return
	}
	var req struct {
		Code string `json:"code"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeError(w, http.StatusBadRequest, "invalid JSON")
		return
	}
	if len(req.Code) != 6 {
		writeError(w, http.StatusBadRequest, "code must be 6 digits")
		return
	}
	for _, c := range req.Code {
		if c < '0' || c > '9' {
			writeError(w, http.StatusBadRequest, "code must be 6 digits")
			return
		}
	}
	token, err := s.hub.create(req.Code)
	if err != nil {
		status, msg := errorStatus(err)
		writeError(w, status, msg)
		return
	}
	writeJSON(w, http.StatusOK, map[string]string{"token": token})
}

// handleJoin: a helper posts its offer. Relayed to the elder device, which
// verifies the HMAC before continuing. The reply carries the helper token.
func (s *apiServer) handleJoin(w http.ResponseWriter, r *http.Request) {
	code, ok := codeFromPath(r)
	if !ok {
		writeError(w, http.StatusBadRequest, "invalid code")
		return
	}
	env, ok := s.decodeEnvelope(w, r)
	if !ok {
		return
	}
	token, err := s.hub.join(code, event{
		Type: "join",
		TS:   env.TS,
		Auth: env.Auth,
		Body: env.Body,
	})
	if err != nil {
		status, msg := errorStatus(err)
		writeError(w, status, msg)
		return
	}
	writeJSON(w, http.StatusOK, map[string]string{"token": token})
}

// handleAnswer: the elder posts its answer, relayed to the helper.
func (s *apiServer) handleAnswer(w http.ResponseWriter, r *http.Request) {
	code, ok := codeFromPath(r)
	if !ok {
		writeError(w, http.StatusBadRequest, "invalid code")
		return
	}
	env, ok := s.decodeEnvelope(w, r)
	if !ok {
		return
	}
	token := r.URL.Query().Get("token")
	err := s.hub.relay(code, "elder", token, event{
		Type: "answer",
		TS:   env.TS,
		Auth: env.Auth,
		Body: env.Body,
	})
	if err != nil {
		status, msg := errorStatus(err)
		writeError(w, status, msg)
		return
	}
	writeJSON(w, http.StatusOK, map[string]bool{"ok": true})
}

// handleReject: the elder reports a join whose HMAC failed to verify
// (wrong security code). The helper sees the reject event; retries stay
// possible until the failure limit destroys the room.
func (s *apiServer) handleReject(w http.ResponseWriter, r *http.Request) {
	code, ok := codeFromPath(r)
	if !ok {
		writeError(w, http.StatusBadRequest, "invalid code")
		return
	}
	env, ok := s.decodeEnvelope(w, r)
	if !ok {
		return
	}
	token := r.URL.Query().Get("token")
	err := s.hub.reject(code, token, event{
		TS:   env.TS,
		Auth: env.Auth,
		Body: env.Body,
	})
	if err != nil {
		status, msg := errorStatus(err)
		writeError(w, status, msg)
		return
	}
	writeJSON(w, http.StatusOK, map[string]bool{"ok": true})
}

// handleEnd: either side ends the session; the peer is notified, the room dies.
func (s *apiServer) handleEnd(w http.ResponseWriter, r *http.Request) {
	code, ok := codeFromPath(r)
	if !ok {
		writeError(w, http.StatusBadRequest, "invalid code")
		return
	}
	env, ok := s.decodeEnvelope(w, r)
	if !ok {
		return
	}
	token := r.URL.Query().Get("token")
	err := s.hub.end(code, token, event{
		TS:   env.TS,
		Auth: env.Auth,
		Body: env.Body,
	})
	if err != nil {
		status, msg := errorStatus(err)
		writeError(w, status, msg)
		return
	}
	writeJSON(w, http.StatusOK, map[string]bool{"ok": true})
}

// handleEvents streams signaling events to one role over SSE.
func (s *apiServer) handleEvents(w http.ResponseWriter, r *http.Request) {
	code, ok := codeFromPath(r)
	if !ok {
		writeError(w, http.StatusBadRequest, "invalid code")
		return
	}
	role := r.URL.Query().Get("role")
	if role != "elder" && role != "helper" {
		writeError(w, http.StatusBadRequest, "role must be elder or helper")
		return
	}
	sub, replay, err := s.hub.subscribe(code, role, r.URL.Query().Get("token"))
	if err != nil {
		status, msg := errorStatus(err)
		writeError(w, status, msg)
		return
	}
	defer s.hub.unsubscribe(code, role, sub)

	flusher, ok := w.(http.Flusher)
	if !ok {
		writeError(w, http.StatusInternalServerError, "streaming unsupported")
		return
	}
	w.Header().Set("Content-Type", "text/event-stream")
	w.Header().Set("Connection", "keep-alive")
	fmt.Fprintf(w, "retry: 3000\n\n")
	// Flush any events that arrived while the client was disconnected.
	for _, ev := range replay {
		writeEvent(w, ev)
	}
	flusher.Flush()

	heartbeat := time.NewTicker(15 * time.Second)
	defer heartbeat.Stop()
	for {
		select {
		case <-r.Context().Done():
			return
		case <-heartbeat.C:
			s.hub.touch(code)
			fmt.Fprint(w, ": hb\n\n")
			flusher.Flush()
		case ev, ok := <-sub.ch:
			if !ok {
				// Room destroyed or subscriber replaced: end the stream.
				return
			}
			writeEvent(w, ev)
			flusher.Flush()
		}
	}
}

// writeEvent serializes one SSE data frame.
func writeEvent(w http.ResponseWriter, ev event) {
	b, err := json.Marshal(ev)
	if err != nil {
		return
	}
	fmt.Fprintf(w, "data: %s\n\n", b)
}
