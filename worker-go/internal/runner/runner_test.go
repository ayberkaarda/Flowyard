package runner

import (
	"context"
	"encoding/json"
	"io"
	"log/slog"
	"strings"
	"sync"
	"testing"
	"time"

	"flowyard/worker-go/internal/client"
	"flowyard/worker-go/internal/handler"
	"flowyard/worker-go/internal/telemetry"
)

// fakeAPI scripts the worker API for the runner tests (ADR 0012 test 19).
type fakeAPI struct {
	mu          sync.Mutex
	registerErr error
	tasks       []client.Task
	claimErrs   []error
	claims      []claimCall
	heartbeat   func(leases []client.Lease) (*client.Heartbeat, error)
	completes   []string
	fails       []string
	releases    []string
	logs        []string
	ended       bool
	session     *client.Session
	onLogs      func(ctx context.Context, call logCall) error
	logCalls    []logCall
	onClaim     func(n int)
	onComplete  func(t *client.Task) *client.Result
	// logsResult is the result of every call of /logs ("" is written).
	logsResult string
	// storedAtRelease are the lines the API had when a task was handed back.
	storedAtRelease []string
}

// logCall is one call of /logs as the API saw it.
type logCall struct {
	task  string
	seq   int
	lines string
}

type claimCall struct {
	reconcile bool
	held      []string
}

func session() *client.Session {
	return &client.Session{SessionID: "s", WorkerID: "pool:w", LeaseMillis: 600, HeartbeatMillis: 200, PollMillis: 20,
		MaxPollMillis: 40, MaxClaimBatch: 8, MaxOutputBytes: 4 << 20, MaxLogLinesPerCall: 100, MaxLogMessageChars: 4000}
}

func (f *fakeAPI) Register(context.Context, client.Registration) (*client.Session, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.registerErr != nil {
		return nil, f.registerErr
	}
	if f.session != nil {
		return f.session, nil
	}
	return session(), nil
}
func (f *fakeAPI) End(context.Context) error { f.mu.Lock(); f.ended = true; f.mu.Unlock(); return nil }
func (f *fakeAPI) SetSession(string)         {}
func (f *fakeAPI) Claim(_ context.Context, max int, reconcile bool, held []string) (*client.Claim, error) {
	f.mu.Lock()
	f.claims = append(f.claims, claimCall{reconcile, append([]string(nil), held...)})
	n := len(f.claims)
	f.mu.Unlock()
	if f.onClaim != nil {
		f.onClaim(n)
	}
	f.mu.Lock()
	defer f.mu.Unlock()
	if len(f.claimErrs) > 0 {
		err := f.claimErrs[0]
		f.claimErrs = f.claimErrs[1:]
		if err != nil {
			return nil, err
		}
	}
	take := min(max, len(f.tasks))
	out := f.tasks[:take]
	f.tasks = f.tasks[take:]
	return &client.Claim{Tasks: out, ClaimMillis: []int64{1}}, nil
}
func (f *fakeAPI) Heartbeat(_ context.Context, leases []client.Lease) (*client.Heartbeat, error) {
	if f.heartbeat != nil {
		return f.heartbeat(leases)
	}
	out := &client.Heartbeat{}
	for _, l := range leases {
		out.Leases = append(out.Leases, client.LeaseResult{TaskID: l.TaskID, Result: "renewed",
			LeaseRemainingMillis: 600})
	}
	return out, nil
}
func (f *fakeAPI) FanInOf(context.Context, *client.Task) (*client.FanIn, error) {
	return &client.FanIn{Result: "ok", FanIn: json.RawMessage(`{}`)}, nil
}
func (f *fakeAPI) Logs(ctx context.Context, t *client.Task, seq int, lines []client.LogLine) (*client.Result, error) {
	messages := make([]string, 0, len(lines))
	for _, l := range lines {
		messages = append(messages, l.Message)
	}
	call := logCall{t.TaskID, seq, strings.Join(messages, ",")}
	f.mu.Lock()
	f.logCalls = append(f.logCalls, call)
	f.mu.Unlock()
	if f.onLogs != nil {
		if err := f.onLogs(ctx, call); err != nil {
			return nil, err
		}
	}
	f.mu.Lock()
	defer f.mu.Unlock()
	f.logs = append(f.logs, messages...)
	if f.logsResult != "" {
		return &client.Result{Result: f.logsResult}, nil
	}
	return &client.Result{Result: "written"}, nil
}
func (f *fakeAPI) Complete(_ context.Context, t *client.Task, output json.RawMessage, lines []client.LogLine) (*client.Result, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	for _, l := range lines {
		f.logs = append(f.logs, l.Message)
	}
	f.completes = append(f.completes, t.TaskID+"="+string(output))
	if f.onComplete != nil {
		return f.onComplete(t), nil
	}
	return &client.Result{Result: "succeeded"}, nil
}
func (f *fakeAPI) Fail(_ context.Context, t *client.Task, kind, message string, _ []client.LogLine) (*client.Result, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.fails = append(f.fails, t.TaskID+"/"+kind+"/"+message)
	return &client.Result{Result: "retry_scheduled"}, nil
}
func (f *fakeAPI) Release(_ context.Context, t *client.Task, reason string) (*client.Result, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.releases = append(f.releases, t.TaskID+"/"+reason)
	f.storedAtRelease = append([]string(nil), f.logs...)
	return &client.Result{Result: "released"}, nil
}

func (f *fakeAPI) snapshot() fakeAPI {
	f.mu.Lock()
	defer f.mu.Unlock()
	return fakeAPI{completes: append([]string(nil), f.completes...), fails: append([]string(nil), f.fails...),
		releases: append([]string(nil), f.releases...), logs: append([]string(nil), f.logs...),
		logCalls:        append([]logCall(nil), f.logCalls...),
		storedAtRelease: append([]string(nil), f.storedAtRelease...),
		claims:          append([]claimCall(nil), f.claims...), ended: f.ended}
}

func task(id, h, input string, leaseMs, timeoutMs int64) client.Task {
	return client.Task{TaskID: id, RunID: "r", TaskKey: id, Handler: h, Attempt: 1, MaxAttempts: 3, LeaseToken: "tok-" + id,
		LeaseRemainingMillis: leaseMs, TimeoutRemainingMillis: timeoutMs, Input: json.RawMessage(input),
		Params: json.RawMessage(`{}`)}
}

func newRunner(api *fakeAPI, grace time.Duration) *Runner {
	seed := int64(1)
	log := slog.New(slog.NewTextHandler(io.Discard, nil))
	return New(api, handler.Builtins(&seed), Settings{Instance: "w", Concurrency: 4, ShutdownGrace: grace},
		telemetry.Worker{R: telemetry.NewRegistry("w")}, log)
}

// runFor runs the runner, stops it after d and returns its exit code.
func runFor(r *Runner, d time.Duration) int {
	stop := make(chan struct{})
	done := make(chan int, 1)
	go func() { done <- r.Run(stop) }()
	time.Sleep(d)
	close(stop)
	select {
	case code := <-done:
		return code
	case <-time.After(10 * time.Second):
		return -1
	}
}

func waitFor(t *testing.T, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		if cond() {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatal("condition not met in time")
}

func TestEchoCompletesWithItsOutputAndLogLineAndTheSessionEnds(t *testing.T) {
	api := &fakeAPI{tasks: []client.Task{task("a", "echo", `{"v":9007199254740993}`, 600, 60000)}}
	if code := runFor(newRunner(api, time.Second), 300*time.Millisecond); code != ExitOK {
		t.Fatalf("exit %d", code)
	}
	s := api.snapshot()
	if len(s.completes) != 1 || s.completes[0] != `a={"v":9007199254740993}` {
		t.Fatalf("completes %v", s.completes)
	}
	if !strings.Contains(strings.Join(s.logs, ","), "echo") || !s.ended {
		t.Fatalf("logs %v ended %v", s.logs, s.ended)
	}
	if len(s.claims) == 0 || !s.claims[0].reconcile {
		t.Fatal("the first claim of a new session must reconcile")
	}
}

func TestACancelledTaskIsStoppedAndNothingIsRecorded(t *testing.T) {
	api := &fakeAPI{tasks: []client.Task{task("s", "sleep", `{"millis":5000}`, 600, 60000)}}
	api.heartbeat = func(leases []client.Lease) (*client.Heartbeat, error) {
		out := &client.Heartbeat{}
		for _, l := range leases {
			out.Leases = append(out.Leases, client.LeaseResult{TaskID: l.TaskID, Result: "cancelled"})
		}
		return out, nil
	}
	r := newRunner(api, time.Second)
	if code := runFor(r, 700*time.Millisecond); code != ExitOK {
		t.Fatalf("exit %d", code)
	}
	s := api.snapshot()
	if len(s.completes)+len(s.fails)+len(s.releases) != 0 {
		t.Fatalf("a cancelled task must record nothing: %v %v %v", s.completes, s.fails, s.releases)
	}
}

func TestAClaimTooOldToStartIsHandedBack(t *testing.T) {
	api := &fakeAPI{tasks: []client.Task{task("o", "echo", `1`, 150, 60000)}}
	runFor(newRunner(api, time.Second), 200*time.Millisecond)
	if s := api.snapshot(); len(s.releases) != 1 || s.releases[0] != "o/stale_claim" {
		t.Fatalf("releases %v", s.releases)
	}
}

func TestTheDeadlineFailsTheAttemptAsATimeout(t *testing.T) {
	api := &fakeAPI{tasks: []client.Task{task("d", "sleep", `{"millis":5000}`, 600, 150)}}
	runFor(newRunner(api, time.Second), 500*time.Millisecond)
	if s := api.snapshot(); len(s.fails) != 1 || !strings.HasPrefix(s.fails[0], "d/timeout/attempt timed out after") {
		t.Fatalf("fails %v", s.fails)
	}
}

func TestWithoutRenewalsTheLeaseIsGivenUpBeforeItExpires(t *testing.T) {
	api := &fakeAPI{tasks: []client.Task{task("g", "sleep", `{"millis":5000}`, 600, 60000)}}
	api.heartbeat = func([]client.Lease) (*client.Heartbeat, error) {
		return nil, &client.Problem{Status: 503, Code: "UNAVAILABLE"}
	}
	start := time.Now()
	runFor(newRunner(api, 2*time.Second), 900*time.Millisecond)
	s := api.snapshot()
	if len(s.completes)+len(s.fails) != 0 {
		t.Fatalf("a given-up task must record nothing: %v %v", s.completes, s.fails)
	}
	if time.Since(start) > 5*time.Second {
		t.Fatal("the give-up did not stop the handler")
	}
}

func TestAFailedClaimIsFollowedByAReconcilingClaimListingHeldTasks(t *testing.T) {
	api := &fakeAPI{tasks: []client.Task{task("h", "sleep", `{"millis":400}`, 600, 60000)},
		claimErrs: []error{nil, &client.Problem{Status: 503, Code: "UNAVAILABLE"}}}
	runFor(newRunner(api, time.Second), 300*time.Millisecond)
	s := api.snapshot()
	found := false
	for i, c := range s.claims {
		if i >= 2 && c.reconcile && len(c.held) == 1 && c.held[0] == "h" {
			found = true
		}
	}
	if !found {
		t.Fatalf("claims %+v", s.claims)
	}
}

func TestAReplacedSessionStopsTheProcess(t *testing.T) {
	api := &fakeAPI{claimErrs: []error{&client.Problem{Status: 409, Code: "SESSION_REPLACED"}}}
	r := newRunner(api, time.Second)
	stop := make(chan struct{})
	defer close(stop)
	if code := r.Run(stop); code != ExitReplaced {
		t.Fatalf("exit %d", code)
	}
}

func TestMissingHandlersEndTheProcessWithAConfigurationError(t *testing.T) {
	api := &fakeAPI{registerErr: &client.Problem{Status: 409, Code: "HANDLERS_MISSING", Detail: "http.call"}}
	stop := make(chan struct{})
	defer close(stop)
	if code := newRunner(api, time.Second).Run(stop); code != ExitConfig {
		t.Fatalf("exit %d", code)
	}
}

func TestShutdownHandsBackTasksStillRunningAfterTheGrace(t *testing.T) {
	api := &fakeAPI{tasks: []client.Task{task("z", "sleep", `{"millis":5000}`, 600, 60000)}}
	runFor(newRunner(api, 100*time.Millisecond), 150*time.Millisecond)
	waitFor(t, func() bool { return len(api.snapshot().releases) == 1 })
	if s := api.snapshot(); s.releases[0] != "z/shutdown" || !s.ended {
		t.Fatalf("releases %v ended %v", s.releases, s.ended)
	}
}

func TestOutputsWithNulAreReportedAsFailures(t *testing.T) {
	api := &fakeAPI{tasks: []client.Task{task("n", "echo", `{"s":"a\u0000b"}`, 600, 60000)}}
	runFor(newRunner(api, time.Second), 300*time.Millisecond)
	if s := api.snapshot(); len(s.fails) != 1 || !strings.Contains(s.fails[0], "U+0000") {
		t.Fatalf("fails %v", s.fails)
	}
}
