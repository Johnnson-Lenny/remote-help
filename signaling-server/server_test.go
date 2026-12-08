package main

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

// ---- test helpers ----

func newTestServer(t *testing.T, mutate func(*Config)) (*httptest.Server, *hub) {
	t.Helper()
	cfg := loadConfig()
	cfg.RoomIdleTTL = time.Hour // never expire unless a test asks for it
	if mutate != nil {
		mutate(&cfg)
	}
	h := newHub(&cfg)
	srv := newAPIServer(h, &cfg)
	ts := httptest.NewServer(srv.routes())
	t.Cleanup(ts.Close)
	return ts, h
}

func postJSON(t *testing.T, client *http.Client, url string, body any) (int, map[string]any) {
	t.Helper()
	b, err := json.Marshal(body)
	if err != nil {
		t.Fatalf("marshal: %v", err)
	}
	resp, err := client.Post(url, "application/json", bytes.NewReader(b))
	if err != nil {
		t.Fatalf("post %s: %v", url, err)
	}
	defer resp.Body.Close()
	var out map[string]any
	if err := json.NewDecoder(resp.Body).Decode(&out); err != nil {
		t.Fatalf("decode response from %s: %v", url, err)
	}
	return resp.StatusCode, out
}

func postEnvelope(body string) map[string]any {
	return map[string]any{"ts": time.Now().Unix(), "body": body, "auth": "test-auth"}
}

// sseStream is one live SSE connection in tests.
type sseStream struct {
	resp   *http.Response
	cancel context.CancelFunc
}

func openSSE(t *testing.T, client *http.Client, base, code, role, token string) *sseStream {
	t.Helper()
	req, err := http.NewRequest("GET", base+apiPrefix+"/rooms/"+code+"/events?role="+role+"&token="+token, nil)
	if err != nil {
		t.Fatalf("new request: %v", err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	req = req.WithContext(ctx)
	resp, err := client.Do(req)
	if err != nil {
		cancel()
		t.Fatalf("open sse: %v", err)
	}
	t.Cleanup(func() { cancel(); resp.Body.Close() })
	return &sseStream{resp: resp, cancel: cancel}
}

// next blocks until one data event arrives.
func (s *sseStream) next(t *testing.T) event {
	t.Helper()
	sc := bufio.NewScanner(s.resp.Body)
	sc.Buffer(make([]byte, 0, 64*1024), 64*1024)
	for sc.Scan() {
		line := strings.TrimSpace(sc.Text())
		if line == "" || strings.HasPrefix(line, ":") || strings.HasPrefix(line, "retry:") {
			continue
		}
		if !strings.HasPrefix(line, "data: ") {
			t.Fatalf("unexpected SSE line %q", line)
		}
		var ev event
		if err := json.Unmarshal([]byte(strings.TrimPrefix(line, "data: ")), &ev); err != nil {
			t.Fatalf("unmarshal event %q: %v", line, err)
		}
		return ev
	}
	t.Fatalf("sse stream ended before an event arrived: %v", sc.Err())
	return event{}
}

func createRoom(t *testing.T, client *http.Client, base, code string) string {
	t.Helper()
	status, out := postJSON(t, client, base+apiPrefix+"/rooms", map[string]any{"code": code})
	if status != http.StatusOK {
		t.Fatalf("create room: status %d body %v", status, out)
	}
	tok, _ := out["token"].(string)
	if tok == "" {
		t.Fatal("create room: empty token")
	}
	return tok
}

func joinRoom(t *testing.T, client *http.Client, base, code, offer string) string {
	t.Helper()
	status, out := postJSON(t, client, base+apiPrefix+"/rooms/"+code+"/join",
		postEnvelope(fmt.Sprintf(`{"offer":%q,"name":"XiaoMing"}`, offer)))
	if status != http.StatusOK {
		t.Fatalf("join: status %d body %v", status, out)
	}
	tok, _ := out["token"].(string)
	if tok == "" {
		t.Fatal("join: empty token")
	}
	return tok
}

// ---- tests ----

func TestHealthz(t *testing.T) {
	ts, _ := newTestServer(t, nil)
	resp, err := http.Get(ts.URL + "/healthz")
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("status %d", resp.StatusCode)
	}
}

func TestCreateConflict(t *testing.T) {
	ts, _ := newTestServer(t, nil)
	c := ts.Client()
	createRoom(t, c, ts.URL, "123456")
	status, out := postJSON(t, c, ts.URL+apiPrefix+"/rooms", map[string]any{"code": "123456"})
	if status != http.StatusConflict {
		t.Fatalf("want 409, got %d %v", status, out)
	}
}

func TestCreateRejectsBadCodes(t *testing.T) {
	ts, _ := newTestServer(t, nil)
	c := ts.Client()
	for _, code := range []string{"12345", "1234567", "12a456", ""} {
		status, _ := postJSON(t, c, ts.URL+apiPrefix+"/rooms", map[string]any{"code": code})
		if status != http.StatusBadRequest {
			t.Fatalf("code %q: want 400, got %d", code, status)
		}
	}
}

func TestFullSignalingFlow(t *testing.T) {
	ts, _ := newTestServer(t, nil)
	c := ts.Client()

	elderToken := createRoom(t, c, ts.URL, "654321")

	// Elder attaches its event stream first.
	elderSSE := openSSE(t, c, ts.URL, "654321", "elder", elderToken)

	// Helper joins with an offer.
	helperToken := joinRoom(t, c, ts.URL, "654321", "offer-sdp")

	// Elder receives the join and posts an answer.
	if ev := elderSSE.next(t); ev.Type != "join" || ev.Auth != "test-auth" || !strings.Contains(ev.Body, "offer-sdp") {
		t.Fatalf("elder got unexpected event: %+v", ev)
	}
	status, out := postJSON(t, c, ts.URL+apiPrefix+"/rooms/654321/answer?token="+elderToken,
		postEnvelope(`{"answer":"answer-sdp"}`))
	if status != http.StatusOK {
		t.Fatalf("answer: %d %v", status, out)
	}

	// Helper attaches its stream (right after join) and gets a replay.
	helperSSE := openSSE(t, c, ts.URL, "654321", "helper", helperToken)
	if ev := helperSSE.next(t); ev.Type != "answer" || !strings.Contains(ev.Body, "answer-sdp") {
		t.Fatalf("helper got unexpected event: %+v", ev)
	}

	// Either side may end; the peer is notified, the room dies.
	status, out = postJSON(t, c, ts.URL+apiPrefix+"/rooms/654321/end?token="+helperToken,
		postEnvelope(`{"reason":"hangup"}`))
	if status != http.StatusOK {
		t.Fatalf("end: %d %v", status, out)
	}
	if ev := elderSSE.next(t); ev.Type != "bye" || !strings.Contains(ev.Body, "hangup") {
		t.Fatalf("elder got unexpected bye: %+v", ev)
	}

	// Room is gone: a new join is rejected.
	status, out = postJSON(t, c, ts.URL+apiPrefix+"/rooms/654321/join", postEnvelope(`{"offer":"x"}`))
	if status != http.StatusNotFound {
		t.Fatalf("join after end: want 404, got %d %v", status, out)
	}
}

func TestJoinReplaysToLateElder(t *testing.T) {
	ts, _ := newTestServer(t, nil)
	c := ts.Client()

	elderToken := createRoom(t, c, ts.URL, "111222")
	// Helper joins before the elder's stream is attached.
	_ = joinRoom(t, c, ts.URL, "111222", "offer-sdp")

	elderSSE := openSSE(t, c, ts.URL, "111222", "elder", elderToken)
	if ev := elderSSE.next(t); ev.Type != "join" || !strings.Contains(ev.Body, "offer-sdp") {
		t.Fatalf("late elder got unexpected event: %+v", ev)
	}
}

func TestSecondJoinRejectedWhileFirstActive(t *testing.T) {
	ts, _ := newTestServer(t, nil)
	c := ts.Client()
	createRoom(t, c, ts.URL, "333444")
	_ = joinRoom(t, c, ts.URL, "333444", "offer-1")
	status, out := postJSON(t, c, ts.URL+apiPrefix+"/rooms/333444/join", postEnvelope(`{"offer":"offer-2"}`))
	if status != http.StatusConflict {
		t.Fatalf("want 409 for second join, got %d %v", status, out)
	}
}

func TestRejectRetriesThenDestroysRoom(t *testing.T) {
	ts, _ := newTestServer(t, nil)
	c := ts.Client()
	code := "777888"

	elderToken := createRoom(t, c, ts.URL, code)
	elderSSE := openSSE(t, c, ts.URL, code, "elder", elderToken)

	// First join has a wrong security code: elder rejects, helper slot frees.
	_ = joinRoom(t, c, ts.URL, code, "bad-auth-offer")
	_ = elderSSE.next(t) // the join event
	status, out := postJSON(t, c, ts.URL+apiPrefix+"/rooms/"+code+"/reject?token="+elderToken,
		postEnvelope(`{"reason":"bad-auth"}`))
	if status != http.StatusOK {
		t.Fatalf("reject 1: %d %v", status, out)
	}

	// A corrected retry can join again.
	_ = joinRoom(t, c, ts.URL, code, "retry-offer")
	_ = elderSSE.next(t)
	status, out = postJSON(t, c, ts.URL+apiPrefix+"/rooms/"+code+"/reject?token="+elderToken,
		postEnvelope(`{"reason":"bad-auth"}`))
	if status != http.StatusOK {
		t.Fatalf("reject 2: %d %v", status, out)
	}

	// Third failure destroys the room.
	_ = joinRoom(t, c, ts.URL, code, "third-offer")
	_ = elderSSE.next(t)
	status, out = postJSON(t, c, ts.URL+apiPrefix+"/rooms/"+code+"/reject?token="+elderToken,
		postEnvelope(`{"reason":"bad-auth"}`))
	if status != http.StatusOK {
		t.Fatalf("reject 3: %d %v", status, out)
	}
	status, out = postJSON(t, c, ts.URL+apiPrefix+"/rooms/"+code+"/join", postEnvelope(`{"offer":"x"}`))
	if status != http.StatusNotFound {
		t.Fatalf("join after 3 rejects: want 404, got %d %v", status, out)
	}
}

func TestEnvelopeTimestampWindow(t *testing.T) {
	ts, _ := newTestServer(t, nil)
	c := ts.Client()
	createRoom(t, c, ts.URL, "999000")

	stale := map[string]any{"ts": time.Now().Add(-10 * time.Minute).Unix(), "body": `{}`, "auth": "x"}
	status, _ := postJSON(t, c, ts.URL+apiPrefix+"/rooms/999000/join", stale)
	if status != http.StatusBadRequest {
		t.Fatalf("stale ts: want 400, got %d", status)
	}
}

func TestTokensRequired(t *testing.T) {
	ts, _ := newTestServer(t, nil)
	c := ts.Client()
	code := "222333"
	elderToken := createRoom(t, c, ts.URL, code)
	_ = joinRoom(t, c, ts.URL, code, "offer")

	for _, tok := range []string{"", "wrong-token"} {
		status, _ := postJSON(t, c, ts.URL+apiPrefix+"/rooms/"+code+"/answer?token="+tok,
			postEnvelope(`{"answer":"x"}`))
		if status != http.StatusForbidden {
			t.Fatalf("token %q: want 403, got %d", tok, status)
		}
	}
	// Correct elder token works.
	status, _ := postJSON(t, c, ts.URL+apiPrefix+"/rooms/"+code+"/answer?token="+elderToken,
		postEnvelope(`{"answer":"x"}`))
	if status != http.StatusOK {
		t.Fatalf("correct token: want 200, got %d", status)
	}
}

func TestElderEndWithoutHelper(t *testing.T) {
	ts, _ := newTestServer(t, nil)
	c := ts.Client()
	code := "444555"
	elderToken := createRoom(t, c, ts.URL, code)

	status, out := postJSON(t, c, ts.URL+apiPrefix+"/rooms/"+code+"/end?token="+elderToken,
		postEnvelope(`{"reason":"cancelled"}`))
	if status != http.StatusOK {
		t.Fatalf("elder end without helper: %d %v", status, out)
	}
	status, _ = postJSON(t, c, ts.URL+apiPrefix+"/rooms/"+code+"/join", postEnvelope(`{"offer":"x"}`))
	if status != http.StatusNotFound {
		t.Fatalf("join after end: want 404, got %d", status)
	}
}

func TestCreateRateLimited(t *testing.T) {
	ts, _ := newTestServer(t, nil)
	c := ts.Client()
	last := http.StatusOK
	for i := 0; i < 7; i++ {
		status, _ := postJSON(t, c, ts.URL+apiPrefix+"/rooms",
			map[string]any{"code": fmt.Sprintf("%06d", i)})
		last = status
		if status == http.StatusTooManyRequests {
			break
		}
	}
	if last != http.StatusTooManyRequests {
		t.Fatalf("expected 429 after burst, last status %d", last)
	}
}

func TestSweepRemovesIdleRooms(t *testing.T) {
	ts, h := newTestServer(t, nil)
	c := ts.Client()
	createRoom(t, c, ts.URL, "666777")

	// Backdate the room as if idle for an hour, then sweep.
	h.mu.Lock()
	r := h.rooms["666777"]
	h.mu.Unlock()
	if r == nil {
		t.Fatal("room missing")
	}
	h.mu.Lock()
	r.lastActive = time.Now().Add(-2 * time.Hour)
	h.mu.Unlock()
	h.sweep()

	status, _ := postJSON(t, c, ts.URL+apiPrefix+"/rooms/666777/join", postEnvelope(`{"offer":"x"}`))
	if status != http.StatusNotFound {
		t.Fatalf("join after sweep: want 404, got %d", status)
	}
}

func TestBodySizeLimited(t *testing.T) {
	ts, _ := newTestServer(t, func(cfg *Config) { cfg.BodyLimit = 1024 })
	c := ts.Client()
	createRoom(t, c, ts.URL, "888999")

	huge := strings.Repeat("x", 2048)
	status, _ := postJSON(t, c, ts.URL+apiPrefix+"/rooms/888999/join", postEnvelope(`{"offer":"`+huge+`"}`))
	if status != http.StatusBadRequest {
		t.Fatalf("oversized body: want 400, got %d", status)
	}
}
