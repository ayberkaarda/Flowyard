package client

import (
	"context"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"sync/atomic"
	"testing"
)

const token = "fyw_pool_0123456789abcdefghijklmnopqrstuvwxyzABCDEFG"

func TestRedirectsAreNotFollowedAndTheCredentialStaysAtItsOrigin(t *testing.T) {
	var leaked atomic.Bool
	other := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "" {
			leaked.Store(true)
		}
	}))
	defer other.Close()
	api := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, other.URL+"/steal", http.StatusTemporaryRedirect)
	}))
	defer api.Close()
	base, _ := url.Parse(api.URL)
	c, err := New(base, token, "", "test")
	if err != nil {
		t.Fatal(err)
	}
	_, err = c.Claim(context.Background(), 1, false, nil)
	if err == nil {
		t.Fatal("a redirect must not be a success")
	}
	if leaked.Load() {
		t.Fatal("the credential reached another origin")
	}
	if strings.Contains(err.Error(), token) {
		t.Fatal("an error must never contain the credential")
	}
}

func TestProblemsAndSessionHeader(t *testing.T) {
	var sessions []string
	api := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		sessions = append(sessions, r.Header.Get("Flowyard-Session"))
		body, _ := io.ReadAll(r.Body)
		if strings.Contains(r.URL.Path, "/sessions") && !strings.Contains(r.URL.Path, "end") {
			w.WriteHeader(201)
			_, _ = io.WriteString(w, `{"sessionId":"s-1","workerId":"pool:w","leaseMillis":30000,"heartbeatMillis":10000,`+
				`"pollMillis":200,"maxPollMillis":2000,"maxClaimBatch":32,"maxOutputBytes":4194304,`+
				`"maxLogLinesPerCall":100,"maxLogMessageChars":4000,"features":[]}`)
			return
		}
		if strings.Contains(string(body), `"reconcile":true`) && !strings.Contains(string(body), `"held":[]`) {
			t.Errorf("a reconcile without held tasks must send an empty held list: %s", body)
		}
		w.Header().Set("Content-Type", "application/problem+json")
		w.Header().Set("Retry-After", "2")
		w.WriteHeader(429)
		_, _ = io.WriteString(w, `{"status":429,"code":"RATE_LIMITED","detail":"slow down"}`)
	}))
	defer api.Close()
	base, _ := url.Parse(api.URL)
	c, _ := New(base, token, "", "test")
	s, err := c.Register(context.Background(), Registration{Protocol: 1})
	if err != nil || s.SessionID != "s-1" {
		t.Fatalf("register: %v %+v", err, s)
	}
	c.SetSession(s.SessionID)
	_, err = c.Claim(context.Background(), 1, true, nil)
	p, ok := AsProblem(err)
	if !ok || p.Code != "RATE_LIMITED" || !p.Retryable() || p.RetryAfterMillis != 0 && p.RetryAfterMillis < 1000 {
		t.Fatalf("problem %+v", p)
	}
	if sessions[0] != "" || sessions[1] != "s-1" {
		t.Fatalf("session header %v: none on registration, the session afterwards", sessions)
	}
}

func TestALogBatchCarriesItsNumberOnlyWhenItHasOne(t *testing.T) {
	var bodies []string
	api := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		body, _ := io.ReadAll(r.Body)
		bodies = append(bodies, string(body))
		_, _ = io.WriteString(w, `{"result":"written","written":0,"replayed":true}`)
	}))
	defer api.Close()
	base, _ := url.Parse(api.URL)
	c, _ := New(base, token, "", "test")
	task := &Task{TaskID: "t", LeaseToken: "l", Attempt: 2}
	lines := []LogLine{{Level: "INFO", Message: "m"}}
	for _, seq := range []int{0, 7} {
		answer, err := c.Logs(context.Background(), task, seq, lines)
		if err != nil || answer.Result != "written" || !answer.Replayed {
			t.Fatalf("answer %+v, %v", answer, err)
		}
	}
	if strings.Contains(bodies[0], "seq") {
		t.Fatalf("an older API refuses the member: %s", bodies[0])
	}
	if !strings.Contains(bodies[1], `"seq":7`) {
		t.Fatalf("no number: %s", bodies[1])
	}
}
