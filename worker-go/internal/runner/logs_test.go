package runner

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"flowyard/worker-go/internal/client"
	"flowyard/worker-go/internal/handler"
)

var errReplyLost = errors.New("worker API /logs: EOF")

// talkingAPI is an API that recognises numbered batches (unless told otherwise), with one task for the handler
// "talk" and a lease long enough not to matter.
func talkingAPI(features ...string) *fakeAPI {
	s := session()
	s.Features = features
	api := &fakeAPI{session: s, tasks: []client.Task{task("t", "talk", `1`, 30000, 60000)}}
	api.heartbeat = func(leases []client.Lease) (*client.Heartbeat, error) {
		out := &client.Heartbeat{}
		for _, l := range leases {
			out.Leases = append(out.Leases, client.LeaseResult{TaskID: l.TaskID, Result: "renewed",
				LeaseRemainingMillis: 30000})
		}
		return out, nil
	}
	return api
}

func talker(api *fakeAPI, talk handler.Handler) *Runner {
	r := newRunner(api, 5*time.Second)
	r.handlers["talk"] = talk
	return r
}

// started runs r until the test ends.
func started(t *testing.T, r *Runner) {
	stop := make(chan struct{})
	done := make(chan struct{})
	go func() { defer close(done); r.Run(stop) }()
	t.Cleanup(func() {
		close(stop)
		select {
		case <-done:
		case <-time.After(10 * time.Second):
			t.Error("the runner did not stop")
		}
	})
}

func completed(api *fakeAPI) func() bool {
	return func() bool { return len(api.snapshot().completes) > 0 }
}

// say logs one line, then waits until the API has seen n calls of /logs.
func say(api *fakeAPI, c *handler.Context, line string, n int) {
	c.Log("INFO", line)
	for deadline := time.Now().Add(5 * time.Second); time.Now().Before(deadline); time.Sleep(5 * time.Millisecond) {
		if len(api.snapshot().logCalls) >= n {
			return
		}
	}
}

func TestLogBatchesAreNumberedFromOneAndKeepTheirOrder(t *testing.T) {
	api := talkingAPI("log-seq")
	started(t, talker(api, func(_ context.Context, c *handler.Context) (json.RawMessage, error) {
		say(api, c, "a", 1)
		say(api, c, "b", 2)
		c.Log("INFO", "c")
		return nil, nil
	}))
	waitFor(t, completed(api))
	s := api.snapshot()
	if want := []logCall{{"t", 1, "a"}, {"t", 2, "b"}}; !slices.Equal(s.logCalls, want) {
		t.Fatalf("calls %v, want %v", s.logCalls, want)
	}
	if strings.Join(s.logs, "") != "abc" {
		t.Fatalf("logs %v", s.logs)
	}
}

func TestABatchIsRepeatedWithItsNumberAndItsLines(t *testing.T) {
	api := talkingAPI("log-seq")
	failures := []error{errReplyLost, &client.Problem{Status: 503, Code: "UNAVAILABLE"},
		&client.Problem{Status: 429, Code: "RATE_LIMITED"}}
	api.onLogs = func(context.Context, logCall) error {
		api.mu.Lock()
		defer api.mu.Unlock()
		if len(failures) == 0 {
			return nil
		}
		err := failures[0]
		failures = failures[1:]
		return err
	}
	started(t, talker(api, func(_ context.Context, c *handler.Context) (json.RawMessage, error) {
		say(api, c, "a", 1)
		// Logged while the first batch is being repeated: it must not slip into that batch.
		say(api, c, "b", 5)
		return nil, nil
	}))
	waitFor(t, completed(api))
	want := []logCall{{"t", 1, "a"}, {"t", 1, "a"}, {"t", 1, "a"}, {"t", 1, "a"}, {"t", 2, "b"}}
	if s := api.snapshot(); !slices.Equal(s.logCalls, want) {
		t.Fatalf("calls %v, want %v", s.logCalls, want)
	}
}

func TestWithoutTheFeatureABatchIsSentOnceAndWithoutANumber(t *testing.T) {
	api := talkingAPI()
	api.onLogs = func(context.Context, logCall) error { return errReplyLost }
	started(t, talker(api, func(_ context.Context, c *handler.Context) (json.RawMessage, error) {
		say(api, c, "a", 1)
		time.Sleep(400 * time.Millisecond)
		return nil, nil
	}))
	waitFor(t, completed(api))
	if s := api.snapshot(); !slices.Equal(s.logCalls, []logCall{{"t", 0, "a"}}) {
		t.Fatalf("calls %v", s.logCalls)
	}
}

func TestAnOlderReplicaGetsTheBatchWithoutANumberUntilTheNextRegistration(t *testing.T) {
	api := talkingAPI("log-seq")
	var upgraded atomic.Bool
	api.onLogs = func(_ context.Context, call logCall) error {
		if call.seq > 0 && !upgraded.Load() {
			return &client.Problem{Status: 400, Code: "INVALID_REQUEST", Detail: "unknown member seq"}
		}
		return nil
	}
	started(t, talker(api, func(_ context.Context, c *handler.Context) (json.RawMessage, error) {
		say(api, c, "a", 2)
		say(api, c, "b", 3)
		upgraded.Store(true)
		api.mu.Lock()
		claims := len(api.claims)
		api.claimErrs = []error{&client.Problem{Status: 404, Code: "SESSION_UNKNOWN"}}
		api.mu.Unlock()
		for len(api.snapshot().claims) < claims+2 {
			time.Sleep(5 * time.Millisecond)
		}
		say(api, c, "c", 4)
		return nil, nil
	}))
	waitFor(t, completed(api))
	want := []logCall{{"t", 1, "a"}, {"t", 0, "a"}, {"t", 0, "b"}, {"t", 2, "c"}}
	if s := api.snapshot(); !slices.Equal(s.logCalls, want) {
		t.Fatalf("calls %v, want %v", s.logCalls, want)
	}
}

func TestABatchThatMayBeStoredIsNeverSentWithoutItsNumber(t *testing.T) {
	api := talkingAPI("log-seq")
	failures := []error{errReplyLost, &client.Problem{Status: 400, Code: "INVALID_REQUEST"}}
	api.onLogs = func(context.Context, logCall) error {
		api.mu.Lock()
		defer api.mu.Unlock()
		if len(failures) == 0 {
			return nil
		}
		err := failures[0]
		failures = failures[1:]
		return err
	}
	started(t, talker(api, func(_ context.Context, c *handler.Context) (json.RawMessage, error) {
		say(api, c, "a", 2)
		say(api, c, "b", 3)
		return nil, nil
	}))
	waitFor(t, completed(api))
	want := []logCall{{"t", 1, "a"}, {"t", 1, "a"}, {"t", 2, "b"}}
	if s := api.snapshot(); !slices.Equal(s.logCalls, want) {
		t.Fatalf("calls %v, want %v", s.logCalls, want)
	}
}

func TestAHangingFlushDoesNotDelayTheGiveUp(t *testing.T) {
	api := talkingAPI("log-seq")
	api.tasks[0].LeaseRemainingMillis = 700
	api.heartbeat = func([]client.Lease) (*client.Heartbeat, error) {
		return nil, &client.Problem{Status: 503, Code: "UNAVAILABLE"}
	}
	api.onLogs = hanging
	stopped := make(chan time.Duration, 1)
	started(t, talker(api, func(ctx context.Context, c *handler.Context) (json.RawMessage, error) {
		begin := time.Now()
		c.Log("INFO", "a")
		<-ctx.Done()
		stopped <- time.Since(begin)
		return nil, ctx.Err()
	}))
	select {
	case after := <-stopped:
		// The give-up time is 500 ms after the claim.
		if after > 1500*time.Millisecond {
			t.Fatalf("the handler was stopped after %s", after)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("the handler was not stopped: the flush holds up the give-up check")
	}
	time.Sleep(200 * time.Millisecond)
	if s := api.snapshot(); len(s.completes)+len(s.fails) != 0 {
		t.Fatalf("a given-up task must record nothing: %v %v", s.completes, s.fails)
	}
}

func TestAHandlerIsNotHeldUpByTheLinesItLogs(t *testing.T) {
	api := talkingAPI("log-seq")
	release := make(chan struct{})
	api.onLogs = func(ctx context.Context, _ logCall) error {
		select {
		case <-release:
		case <-ctx.Done():
		}
		return ctx.Err()
	}
	var took atomic.Int64
	started(t, talker(api, func(_ context.Context, c *handler.Context) (json.RawMessage, error) {
		begin := time.Now()
		for i := range 250 {
			c.Log("INFO", fmt.Sprint(i))
		}
		took.Store(int64(time.Since(begin)))
		close(release)
		return nil, nil
	}))
	waitFor(t, completed(api))
	if d := time.Duration(took.Load()); d > time.Second {
		t.Fatalf("logging took %s while a flush was in flight", d)
	}
	s := api.snapshot()
	for i, line := range s.logs {
		if line != fmt.Sprint(i) {
			t.Fatalf("line %d is %s: %v", i, line, s.logs)
		}
	}
	if len(s.logs) != 250 {
		t.Fatalf("%d lines of 250", len(s.logs))
	}
	if carried := 250 - lineCount(s.logCalls); carried > 100 {
		t.Fatalf("the outcome carried %d lines, more than one call may", carried)
	}
}

func rateLimited(context.Context, logCall) error {
	return &client.Problem{Status: 429, Code: "RATE_LIMITED"}
}

func hanging(ctx context.Context, _ logCall) error {
	<-ctx.Done()
	return ctx.Err()
}

func TestLogLinesNeverHoldAnOutcomePastTheAttemptsDeadline(t *testing.T) {
	for name, onLogs := range map[string]func(context.Context, logCall) error{
		"rate limited": rateLimited, "hanging": hanging} {
		t.Run(name, func(t *testing.T) {
			api := talkingAPI("log-seq")
			api.onLogs = onLogs
			api.tasks[0].TimeoutRemainingMillis = 1500
			begin := time.Now()
			started(t, talker(api, func(_ context.Context, c *handler.Context) (json.RawMessage, error) {
				for i := range 250 {
					c.Log("INFO", fmt.Sprint(i))
				}
				time.Sleep(900 * time.Millisecond)
				return nil, nil
			}))
			waitFor(t, completed(api))
			if d := time.Since(begin); d > 1500*time.Millisecond {
				t.Fatalf("the success was sent after %s, the attempt ends after 1.5s", d)
			}
			// None was taken by /logs, so these came with the outcome; how many are left depends on the repeats.
			if logs := api.snapshot().logs; len(logs) > 100 {
				t.Fatalf("the outcome carried %d lines, more than one call may", len(logs))
			}
		})
	}
}

func TestLogLinesHoldAFinishedTaskUpForAShortWhileOnly(t *testing.T) {
	for name, onLogs := range map[string]func(context.Context, logCall) error{
		"rate limited": rateLimited, "hanging": hanging} {
		t.Run(name, func(t *testing.T) {
			api := talkingAPI("log-seq")
			api.onLogs = onLogs
			var ended atomic.Int64
			started(t, talker(api, func(_ context.Context, c *handler.Context) (json.RawMessage, error) {
				for i := range 450 {
					c.Log("INFO", fmt.Sprint(i))
				}
				say(api, c, "last", 1)
				ended.Store(time.Now().UnixNano())
				return nil, nil
			}))
			waitFor(t, completed(api))
			if d := time.Since(time.Unix(0, ended.Load())); d > 1500*time.Millisecond {
				t.Fatalf("the success was sent %s after the handler had returned", d)
			}
		})
	}
}

// logOf is the log of the task t while it runs.
func logOf(r *Runner) *taskLog {
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.held["t"].log
}

func TestAHandlerThatIgnoresItsCancelledContextDoesNotFillTheBuffer(t *testing.T) {
	api := talkingAPI("log-seq")
	api.heartbeat = func(leases []client.Lease) (*client.Heartbeat, error) {
		out := &client.Heartbeat{}
		for _, l := range leases {
			out.Leases = append(out.Leases, client.LeaseResult{TaskID: l.TaskID, Result: "lost"})
		}
		return out, nil
	}
	kept := make(chan int, 1)
	r := newRunner(api, 5*time.Second)
	r.handlers["talk"] = func(ctx context.Context, c *handler.Context) (json.RawMessage, error) {
		<-ctx.Done()
		time.Sleep(100 * time.Millisecond)
		for range 5000 {
			c.Log("INFO", "still here")
		}
		kept <- logOf(r).buffered()
		return nil, nil
	}
	started(t, r)
	if n := <-kept; n != 0 {
		t.Fatalf("%d lines of a lost task are kept", n)
	}
}

func TestTheBufferIsBoundedAndTheLinesItDoesNotTakeAreReported(t *testing.T) {
	api := talkingAPI("log-seq")
	api.onLogs = hanging
	kept := make(chan int, 1)
	r := newRunner(api, 5*time.Second)
	var out lockedBuffer
	r.log = slog.New(slog.NewTextHandler(&out, nil))
	r.handlers["talk"] = func(_ context.Context, c *handler.Context) (json.RawMessage, error) {
		for i := range maxBuffered + 5000 {
			c.Log("INFO", fmt.Sprint(i))
		}
		kept <- logOf(r).buffered()
		return nil, nil
	}
	started(t, r)
	if n := <-kept; n > maxBuffered {
		t.Fatalf("%d lines are kept", n)
	}
	waitFor(t, completed(api))
	if !strings.Contains(out.String(), errBufferFull.Error()) {
		t.Fatalf("the lost lines are not reported: %s", out.String())
	}
}

func TestAUsedUpBudgetEndsTheSending(t *testing.T) {
	api := talkingAPI("log-seq")
	api.logsResult = "budget_exhausted"
	started(t, talker(api, func(_ context.Context, c *handler.Context) (json.RawMessage, error) {
		say(api, c, "a", 1)
		time.Sleep(50 * time.Millisecond)
		for range 200 {
			c.Log("INFO", "b")
		}
		time.Sleep(300 * time.Millisecond)
		return nil, nil
	}))
	waitFor(t, completed(api))
	if s := api.snapshot(); len(s.logCalls) != 1 || len(s.logs) != 1 {
		t.Fatalf("%d calls, %d lines after the budget was used up", len(s.logCalls), len(s.logs))
	}
}

func TestAShutdownStoresTheLinesBeforeTheTaskIsHandedBack(t *testing.T) {
	api := talkingAPI("log-seq")
	inFlight := make(chan struct{})
	api.onLogs = func(ctx context.Context, call logCall) error {
		if call.lines != "a" {
			return nil
		}
		close(inFlight)
		select {
		case <-time.After(400 * time.Millisecond):
		case <-ctx.Done():
		}
		return ctx.Err()
	}
	r := talker(api, func(ctx context.Context, c *handler.Context) (json.RawMessage, error) {
		c.Log("INFO", "a")
		<-inFlight
		c.Log("INFO", "b")
		<-ctx.Done()
		return nil, ctx.Err()
	})
	r.settings.ShutdownGrace = 50 * time.Millisecond
	runFor(r, 200*time.Millisecond)
	s := api.snapshot()
	if !slices.Equal(s.releases, []string{"t/shutdown"}) || strings.Join(s.storedAtRelease, "") != "ab" {
		t.Fatalf("releases %v with the lines %v", s.releases, s.storedAtRelease)
	}
}

func TestABadLineDoesNotSwitchTheNumbersOff(t *testing.T) {
	api := talkingAPI("log-seq")
	api.onLogs = func(_ context.Context, call logCall) error {
		if call.lines == "bad" {
			return &client.Problem{Status: 400, Code: "INVALID_REQUEST", Detail: "unknown level"}
		}
		return nil
	}
	started(t, talker(api, func(_ context.Context, c *handler.Context) (json.RawMessage, error) {
		say(api, c, "bad", 2)
		say(api, c, "good", 3)
		return nil, nil
	}))
	waitFor(t, completed(api))
	want := []logCall{{"t", 1, "bad"}, {"t", 0, "bad"}, {"t", 2, "good"}}
	if s := api.snapshot(); !slices.Equal(s.logCalls, want) {
		t.Fatalf("calls %v, want %v", s.logCalls, want)
	}
}

func lineCount(calls []logCall) int {
	n := 0
	for _, c := range calls {
		n += strings.Count(c.lines, ",") + 1
	}
	return n
}

func TestTheOutcomeIsSentAfterTheFlushInFlight(t *testing.T) {
	api := talkingAPI("log-seq")
	var inFlight, early atomic.Bool
	api.onLogs = func(context.Context, logCall) error {
		inFlight.Store(true)
		time.Sleep(300 * time.Millisecond)
		early.Store(len(api.snapshot().completes) > 0)
		return nil
	}
	started(t, talker(api, func(_ context.Context, c *handler.Context) (json.RawMessage, error) {
		c.Log("INFO", "a")
		for !inFlight.Load() {
			time.Sleep(time.Millisecond)
		}
		c.Log("INFO", "b")
		return nil, nil
	}))
	waitFor(t, completed(api))
	if early.Load() {
		t.Fatal("the outcome overtook a batch: the API drops what comes after it")
	}
	if s := api.snapshot(); strings.Join(s.logs, "") != "ab" {
		t.Fatalf("logs %v", s.logs)
	}
}

func TestABatchIsDroppedAfterItsWindowAndTheOutcomeIsStillRecorded(t *testing.T) {
	api := talkingAPI("log-seq")
	api.onLogs = func(context.Context, logCall) error { return errReplyLost }
	r := talker(api, func(_ context.Context, c *handler.Context) (json.RawMessage, error) {
		say(api, c, "a", 1)
		c.Log("INFO", "b")
		return nil, nil
	})
	r.logWindow = 500 * time.Millisecond
	var out lockedBuffer
	r.log = slog.New(slog.NewTextHandler(&out, nil))
	begin := time.Now()
	started(t, r)
	waitFor(t, completed(api))
	if d := time.Since(begin); d > 2*time.Second {
		t.Fatalf("the outcome waited %s", d)
	}
	s := api.snapshot()
	if len(s.logCalls) < 2 || strings.Join(s.logs, "") != "b" {
		t.Fatalf("calls %v logs %v", s.logCalls, s.logs)
	}
	for _, call := range s.logCalls {
		if call != (logCall{"t", 1, "a"}) {
			t.Fatalf("calls %v", s.logCalls)
		}
	}
	if !strings.Contains(out.String(), "dropped task log lines") {
		t.Fatalf("the drop is not logged: %s", out.String())
	}
}

type lockedBuffer struct {
	mu  sync.Mutex
	buf bytes.Buffer
}

func (b *lockedBuffer) Write(p []byte) (int, error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.Write(p)
}

func (b *lockedBuffer) String() string {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.String()
}

// A handler that logs enough lines to wake the sender and returns at once: both signals are there when the sender looks.
func TestAnEndedTaskKeepsItsLinesForTheOutcomeAlsoWhenTheBufferHadCalled(t *testing.T) {
	for i := range 50 {
		api := talkingAPI("log-seq")
		r := newRunner(api, time.Second)
		r.session = api.session
		l := &taskLog{runner: r, run: &running{task: api.tasks[0]}, deadline: time.Now().Add(time.Minute),
			full: make(chan struct{}, 1), closing: make(chan struct{}), closed: make(chan struct{})}
		l.ctx, l.abort = context.WithCancelCause(context.Background())
		for range flushLines {
			l.add("INFO", "x")
		}
		l.close(100)
		l.send()
		if calls := len(api.snapshot().logCalls); calls > 0 || l.buffered() != flushLines {
			t.Fatalf("round %d: %d calls, %d of %d lines left for the outcome", i, calls, l.buffered(), flushLines)
		}
		l.abort(errTaskOver)
	}
}
