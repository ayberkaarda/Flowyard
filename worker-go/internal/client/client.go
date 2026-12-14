// Package client speaks the worker API (ADR 0012, schema/worker-api.openapi.json). It sends the credential only to
// the configured origin, never follows a redirect, and never puts a lease token or a session id into a URL.
package client

import (
	"bytes"
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"strconv"
	"strings"
	"sync"
	"time"
)

// Problem is a protocol error the API answered (problem+json with a code).
type Problem struct {
	Status           int    `json:"status"`
	Code             string `json:"code"`
	Detail           string `json:"detail"`
	RetryAfterMillis int64  `json:"retryAfterMillis"`
}

func (p *Problem) Error() string {
	return fmt.Sprintf("%d %s: %s", p.Status, p.Code, p.Detail)
}

// Retryable reports whether the call may be repeated later as it is.
func (p *Problem) Retryable() bool {
	return p.Status == http.StatusTooManyRequests || p.Status == http.StatusServiceUnavailable || p.Status >= 500
}

// Session is the API's answer to a registration.
type Session struct {
	SessionID          string   `json:"sessionId"`
	WorkerID           string   `json:"workerId"`
	LeaseMillis        int64    `json:"leaseMillis"`
	HeartbeatMillis    int64    `json:"heartbeatMillis"`
	PollMillis         int64    `json:"pollMillis"`
	MaxPollMillis      int64    `json:"maxPollMillis"`
	MaxClaimBatch      int      `json:"maxClaimBatch"`
	MaxOutputBytes     int      `json:"maxOutputBytes"`
	MaxLogLinesPerCall int      `json:"maxLogLinesPerCall"`
	MaxLogMessageChars int      `json:"maxLogMessageChars"`
	Features           []string `json:"features"`
}

// Registration is what a registration sends.
type Registration struct {
	Protocol    int      `json:"protocol"`
	Instance    string   `json:"instance"`
	Incarnation string   `json:"incarnation"`
	Kind        string   `json:"kind"`
	Version     string   `json:"version"`
	Handlers    []string `json:"handlers"`
	Concurrency int      `json:"concurrency"`
}

// Task is one claimed task. Input and Params are kept as the API sent them: every literal exactly.
type Task struct {
	TaskID                 string          `json:"taskId"`
	RunID                  string          `json:"runId"`
	TaskKey                string          `json:"taskKey"`
	Handler                string          `json:"handler"`
	Attempt                int             `json:"attempt"`
	MaxAttempts            int             `json:"maxAttempts"`
	LeaseToken             string          `json:"leaseToken"`
	LeaseRemainingMillis   int64           `json:"leaseRemainingMillis"`
	TimeoutRemainingMillis int64           `json:"timeoutRemainingMillis"`
	TimeoutMillis          int64           `json:"timeoutMillis"`
	IdempotencyKey         *string         `json:"idempotencyKey"`
	Input                  json.RawMessage `json:"input"`
	Params                 json.RawMessage `json:"params"`
	HasFanIn               bool            `json:"hasFanIn"`
	TraceParent            *string         `json:"traceParent"`
	Tenant                 *string         `json:"tenant"`
	Priority               *int            `json:"priority"`
	QueueWaitMillis        int64           `json:"queueWaitMillis"`
}

// Claim is the answer to a claim.
type Claim struct {
	Tasks       []Task  `json:"tasks"`
	ClaimMillis []int64 `json:"claimMillis"`
	TailRows    int     `json:"tailRows"`
	Fallback    bool    `json:"fallback"`
	Capped      bool    `json:"capped"`
}

// Lease names a held task in a heartbeat.
type Lease struct {
	TaskID     string `json:"taskId"`
	LeaseToken string `json:"leaseToken"`
}

// LeaseResult is the heartbeat's answer for one lease: renewed, timeout, cancelled or lost.
type LeaseResult struct {
	TaskID               string `json:"taskId"`
	Result               string `json:"result"`
	LeaseRemainingMillis int64  `json:"leaseRemainingMillis"`
}

// Heartbeat is the answer to a heartbeat.
type Heartbeat struct {
	Leases     []LeaseResult `json:"leases"`
	Directives []string      `json:"directives"`
}

// LogLine is one task log line.
type LogLine struct {
	Level   string `json:"level"`
	Message string `json:"message"`
}

// Result is the answer to a task call.
type Result struct {
	Result        string `json:"result"`
	Replayed      bool   `json:"replayed"`
	RetryInMillis int64  `json:"retryInMillis"`
	Attempt       int    `json:"attempt"`
	MaxAttempts   int    `json:"maxAttempts"`
	RecordMillis  int64  `json:"recordMillis"`
	Written       int    `json:"written"`
	// Readied is the number of tasks a success recorded now made claimable; 0 on a replay and from an older API.
	Readied int `json:"readied"`
}

// FanIn is the answer to a fan-in read; FanIn keeps the order of its members.
type FanIn struct {
	Result string          `json:"result"`
	FanIn  json.RawMessage `json:"fanIn"`
}

// Client is a worker API client for one credential.
type Client struct {
	base       *url.URL
	credential string
	http       *http.Client
	userAgent  string
	mu         sync.Mutex
	session    string
}

// New builds a client; caFile adds certificates to the system roots.
func New(base *url.URL, credential, caFile, userAgent string) (*Client, error) {
	roots, err := x509.SystemCertPool()
	if err != nil || roots == nil {
		roots = x509.NewCertPool()
	}
	if caFile != "" {
		pem, err := os.ReadFile(caFile)
		if err != nil || !roots.AppendCertsFromPEM(pem) {
			return nil, errors.New("FLOWYARD_WORKER_API_CA_FILE holds no readable PEM certificate")
		}
	}
	transport := &http.Transport{
		Proxy:               nil,
		TLSClientConfig:     &tls.Config{MinVersion: tls.VersionTLS12, RootCAs: roots},
		MaxIdleConnsPerHost: 16,
		IdleConnTimeout:     90 * time.Second,
	}
	return &Client{
		base:       base,
		credential: credential,
		userAgent:  userAgent,
		http: &http.Client{
			Transport: transport,
			Timeout:   10 * time.Second,
			// Never follow a redirect: the credential stays with the configured origin.
			CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
		},
	}, nil
}

// SetSession sets the session id sent with every later call.
func (c *Client) SetSession(id string) {
	c.mu.Lock()
	c.session = id
	c.mu.Unlock()
}

func (c *Client) sessionID() string {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.session
}

// Register registers this process.
func (c *Client) Register(ctx context.Context, r Registration) (*Session, error) {
	var s Session
	return &s, c.call(ctx, "/worker/v1/sessions", r, &s, false, "")
}

// End ends the session.
func (c *Client) End(ctx context.Context) error {
	return c.call(ctx, "/worker/v1/sessions/end", nil, nil, true, "")
}

// Claim claims up to max tasks; with reconcile, held lists the tasks this process is running.
func (c *Client) Claim(ctx context.Context, max int, reconcile bool, held []string) (*Claim, error) {
	body := map[string]any{"max": max}
	if reconcile {
		body["reconcile"] = true
		if held == nil {
			held = []string{}
		}
		body["held"] = held
	}
	var out Claim
	return &out, c.call(ctx, "/worker/v1/claims", body, &out, true, "")
}

// Heartbeat renews the given leases (none keeps the session alive).
func (c *Client) Heartbeat(ctx context.Context, leases []Lease) (*Heartbeat, error) {
	if leases == nil {
		leases = []Lease{}
	}
	var out Heartbeat
	return &out, c.call(ctx, "/worker/v1/heartbeats", map[string]any{"leases": leases}, &out, true, "")
}

// FanInOf reads a join's fan-in.
func (c *Client) FanInOf(ctx context.Context, t *Task) (*FanIn, error) {
	var out FanIn
	return &out, c.call(ctx, "/worker/v1/tasks/"+t.TaskID+"/fan-in", map[string]any{"leaseToken": t.LeaseToken},
		&out, true, tp(t))
}

// Logs appends task log lines. With the feature log-seq, seq numbers the batch (1 and up, rising within a lease), and a
// repeat with the same number and lines is written once; 0 sends no number, and then every call writes.
func (c *Client) Logs(ctx context.Context, t *Task, seq int, lines []LogLine) (*Result, error) {
	body := map[string]any{"leaseToken": t.LeaseToken, "attempt": t.Attempt, "lines": lines}
	if seq > 0 {
		body["seq"] = seq
	}
	var out Result
	return &out, c.call(ctx, "/worker/v1/tasks/"+t.TaskID+"/logs", body, &out, true, tp(t))
}

// Complete records a success; output nil stores no output.
func (c *Client) Complete(ctx context.Context, t *Task, output json.RawMessage, lines []LogLine) (*Result, error) {
	body := map[string]any{"leaseToken": t.LeaseToken, "attempt": t.Attempt}
	if output != nil {
		body["output"] = output
	}
	if len(lines) > 0 {
		body["logs"] = lines
	}
	var out Result
	return &out, c.call(ctx, "/worker/v1/tasks/"+t.TaskID+"/complete", body, &out, true, tp(t))
}

// Fail records a failed attempt: kind is handler_error or timeout.
func (c *Client) Fail(ctx context.Context, t *Task, kind, message string, lines []LogLine) (*Result, error) {
	body := map[string]any{"leaseToken": t.LeaseToken, "attempt": t.Attempt, "kind": kind, "error": message}
	if len(lines) > 0 {
		body["logs"] = lines
	}
	var out Result
	return &out, c.call(ctx, "/worker/v1/tasks/"+t.TaskID+"/fail", body, &out, true, tp(t))
}

// Release hands a task back: shutdown, stale_claim or fan_in_unavailable.
func (c *Client) Release(ctx context.Context, t *Task, reason string) (*Result, error) {
	var out Result
	return &out, c.call(ctx, "/worker/v1/tasks/"+t.TaskID+"/release", map[string]any{
		"leaseToken": t.LeaseToken, "attempt": t.Attempt, "reason": reason}, &out, true, tp(t))
}

func (c *Client) call(ctx context.Context, path string, body any, out any, withSession bool, traceParent string) error {
	var payload []byte
	if body != nil {
		var err error
		if payload, err = json.Marshal(body); err != nil {
			return err
		}
	}
	target := c.base.ResolveReference(&url.URL{Path: strings.TrimSuffix(c.base.Path, "/") + path})
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, target.String(), bytes.NewReader(payload))
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Authorization", "Bearer "+c.credential)
	req.Header.Set("User-Agent", c.userAgent)
	if withSession {
		if s := c.sessionID(); s != "" {
			req.Header.Set("Flowyard-Session", s)
		}
	}
	if traceParent != "" {
		req.Header.Set("traceparent", traceParent)
	}
	resp, err := c.http.Do(req)
	if err != nil {
		// The error names the URL, never the headers.
		return fmt.Errorf("worker API %s: %w", path, redact(err))
	}
	defer resp.Body.Close()
	data, err := io.ReadAll(io.LimitReader(resp.Body, 64<<20))
	if err != nil {
		return fmt.Errorf("worker API %s: reading the answer: %w", path, err)
	}
	if resp.StatusCode >= 300 {
		p := &Problem{Status: resp.StatusCode}
		_ = json.Unmarshal(data, p)
		p.Status = resp.StatusCode
		if p.RetryAfterMillis == 0 {
			if s, err := strconv.Atoi(resp.Header.Get("Retry-After")); err == nil {
				p.RetryAfterMillis = int64(s) * 1000
			}
		}
		if p.Code == "" {
			p.Code = http.StatusText(resp.StatusCode)
		}
		return p
	}
	if out == nil || len(data) == 0 {
		return nil
	}
	dec := json.NewDecoder(bytes.NewReader(data))
	dec.UseNumber()
	return dec.Decode(out)
}

// tp is the task's trace context, forwarded as traceparent so tracing added later has it (ADR 0012).
func tp(t *Task) string {
	if t.TraceParent == nil {
		return ""
	}
	return *t.TraceParent
}

// redact keeps the error but drops anything that could carry a header value.
func redact(err error) error {
	var urlErr *url.Error
	if errors.As(err, &urlErr) {
		return fmt.Errorf("%s: %v", urlErr.Op, urlErr.Err)
	}
	return err
}

// IsCode reports whether err is a problem with the given code.
func IsCode(err error, code string) bool {
	var p *Problem
	return errors.As(err, &p) && p.Code == code
}

// AsProblem returns the problem in err, if any.
func AsProblem(err error) (*Problem, bool) {
	var p *Problem
	ok := errors.As(err, &p)
	return p, ok
}
