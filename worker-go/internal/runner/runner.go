// Package runner is the Go worker's claim loop, heartbeat ticker and task supervisor (ADR 0012). It mirrors the Java
// worker: claim as many tasks as there are free slots, back off on empty claims, renew every held lease each heartbeat
// interval, give a lease up one heartbeat before it could expire, enforce the attempt deadline, and record outcomes
// through the worker API, which decides everything that protects state.
package runner

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"math/rand/v2"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"flowyard/worker-go/internal/client"
	"flowyard/worker-go/internal/handler"
	"flowyard/worker-go/internal/telemetry"
)

// API is the part of the worker API client the runner uses; tests substitute a fake.
type API interface {
	Register(ctx context.Context, r client.Registration) (*client.Session, error)
	End(ctx context.Context) error
	SetSession(id string)
	Claim(ctx context.Context, max int, reconcile bool, held []string) (*client.Claim, error)
	Heartbeat(ctx context.Context, leases []client.Lease) (*client.Heartbeat, error)
	FanInOf(ctx context.Context, t *client.Task) (*client.FanIn, error)
	Logs(ctx context.Context, t *client.Task, seq int, lines []client.LogLine) (*client.Result, error)
	Complete(ctx context.Context, t *client.Task, output json.RawMessage, lines []client.LogLine) (*client.Result, error)
	Fail(ctx context.Context, t *client.Task, kind, message string, lines []client.LogLine) (*client.Result, error)
	Release(ctx context.Context, t *client.Task, reason string) (*client.Result, error)
}

// Clock is the monotonic clock of the runner; tests substitute a fake.
type Clock interface {
	Now() time.Time
}

type realClock struct{}

func (realClock) Now() time.Time { return time.Now() }

// Settings of a runner.
type Settings struct {
	Instance      string
	Version       string
	Concurrency   int
	ShutdownGrace time.Duration
}

// Exit codes of the process.
const (
	ExitOK       = 0
	ExitConfig   = 2
	ExitHalt     = 137
	ExitReplaced = 3
)

// Runner runs tasks until it is stopped.
type Runner struct {
	api      API
	handlers handler.Registry
	settings Settings
	metrics  telemetry.Worker
	log      *slog.Logger
	clock    Clock

	session     *client.Session
	incarnation string
	mu          sync.Mutex
	held        map[string]*running
	reconcile   bool
	slots       chan struct{}
	wg          sync.WaitGroup
	healthy     bool
	// logSeq: the API recognises repeated log batches by their number.
	logSeq    atomic.Bool
	logWindow time.Duration
	// wake ends the idle wait of the claim loop: a success made tasks claimable.
	wake chan struct{}
}

// running is one task in flight.
type running struct {
	task     client.Task
	cancel   context.CancelCauseFunc
	mu       sync.Mutex
	giveUpAt time.Time
	log      *taskLog
}

func (run *running) giveUp() time.Time {
	run.mu.Lock()
	defer run.mu.Unlock()
	return run.giveUpAt
}

// Reasons a task's context is cancelled.
var (
	errLost      = errors.New("lease lost")
	errCancelled = errors.New("run cancelled")
	errGiveUp    = errors.New("lease not renewed in time")
	errShutdown  = errors.New("shutdown")
)

// New builds a runner.
func New(api API, handlers handler.Registry, settings Settings, metrics telemetry.Worker, log *slog.Logger) *Runner {
	return &Runner{api: api, handlers: handlers, settings: settings, metrics: metrics, log: log, clock: realClock{},
		held: map[string]*running{}, slots: make(chan struct{}, settings.Concurrency),
		incarnation: newUUID(), logWindow: logWindow,
		wake: make(chan struct{}, 1)}
}

// current is the session of the last registration.
func (r *Runner) current() *client.Session {
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.session
}

// Healthy reports whether the runner has a session.
func (r *Runner) Healthy() bool {
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.healthy
}

// WorkerID is the session's worker id ("" before registration).
func (r *Runner) WorkerID() string {
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.session == nil {
		return ""
	}
	return r.session.WorkerID
}

// Run registers, then claims and runs tasks until stop is closed; it returns the process exit code. A second close
// of hardStop abandons in-flight tasks at once.
func (r *Runner) Run(stop <-chan struct{}) int {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	if code, ok := r.register(ctx, stop); !ok {
		return code
	}
	halt := make(chan int, 1)
	heartbeatDone := make(chan struct{})
	go func() {
		defer close(heartbeatDone)
		r.heartbeats(ctx, halt)
	}()
	code := r.claimLoop(ctx, stop, halt)
	if code != ExitOK {
		return code
	}
	r.shutdown()
	cancel()
	<-heartbeatDone
	endCtx, endCancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer endCancel()
	if err := r.api.End(endCtx); err != nil {
		r.log.Warn("could not end the session", "error", err.Error())
	}
	return ExitOK
}

// register registers this process: WORKER_ID_IN_USE and 401 are retried, HANDLERS_MISSING and PROTOCOL_VERSION end it.
func (r *Runner) register(ctx context.Context, stop <-chan struct{}) (int, bool) {
	backoff := time.Second
	var unauthorizedSince time.Time
	for {
		s, err := r.api.Register(ctx, client.Registration{Protocol: 1, Instance: r.settings.Instance,
			Incarnation: r.incarnation, Kind: "go", Version: r.settings.Version, Handlers: r.handlers.Names(),
			Concurrency: r.settings.Concurrency})
		if err == nil {
			r.mu.Lock()
			r.session = s
			r.healthy = true
			// The first claim of every new session hands back what a dead incarnation of this id still holds.
			r.reconcile = true
			r.mu.Unlock()
			r.logSeq.Store(slices.Contains(s.Features, "log-seq"))
			r.api.SetSession(s.SessionID)
			r.metrics.R.SetWorkerID(s.WorkerID)
			r.log.Info("registered", "worker_id", s.WorkerID, "lease_ms", s.LeaseMillis,
				"heartbeat_ms", s.HeartbeatMillis)
			return 0, true
		}
		p, isProblem := client.AsProblem(err)
		switch {
		case isProblem && (p.Code == "HANDLERS_MISSING" || p.Code == "PROTOCOL_VERSION"):
			r.log.Error("the API refused this worker", "code", p.Code, "detail", p.Detail)
			return ExitConfig, false
		case isProblem && p.Status == 401:
			if unauthorizedSince.IsZero() {
				unauthorizedSince = r.clock.Now()
			} else if r.clock.Now().Sub(unauthorizedSince) > 30*time.Second {
				r.log.Error("the worker credential is not accepted (unknown, revoked or expired)")
				return ExitConfig, false
			}
		case isProblem && p.Code == "WORKER_ID_IN_USE":
			r.log.Warn("worker id in use by a live session; retrying until it expires", "detail", p.Detail)
		default:
			r.log.Warn("registration failed; retrying", "error", err.Error())
		}
		select {
		case <-stop:
			return ExitOK, false
		case <-time.After(backoff):
		}
		backoff = min(backoff*2, 5*time.Second)
	}
}

func (r *Runner) claimLoop(ctx context.Context, stop <-chan struct{}, halt <-chan int) int {
	poll := time.Duration(r.session.PollMillis) * time.Millisecond
	maxPoll := time.Duration(r.session.MaxPollMillis) * time.Millisecond
	idle := poll
	for {
		select {
		case <-stop:
			return ExitOK
		case code := <-halt:
			return code
		default:
		}
		// Wait for a free slot.
		select {
		case r.slots <- struct{}{}:
		case <-stop:
			return ExitOK
		case code := <-halt:
			return code
		}
		free := 1
		for free < r.settings.Concurrency {
			select {
			case r.slots <- struct{}{}:
				free++
				continue
			default:
			}
			break
		}
		// The tasks behind the signals so far are committed, so this claim can find them, and one is enough for all of
		// them; a later signal is for the next claim. It may still miss them: the server can be asking only one lane
		// for a moment, or have given up on its claim locks. Then the next poll finds them.
		select {
		case <-r.wake:
		default:
		}
		r.mu.Lock()
		reconcile := r.reconcile
		held := r.heldIDs()
		r.mu.Unlock()
		sent := r.clock.Now()
		callCtx, cancel := context.WithTimeout(ctx, 10*time.Second)
		claim, err := r.api.Claim(callCtx, free, reconcile, held)
		cancel()
		received := r.clock.Now()
		if err != nil {
			r.releaseSlots(free)
			if code, stopNow := r.claimFailed(ctx, err, stop); stopNow {
				return code
			}
			// Not woken: the API may be overloaded, and the next claim reconciles, which counts against the rate.
			r.wait(idle, stop, nil)
			idle = min(idle*2, maxPoll)
			continue
		}
		r.mu.Lock()
		r.reconcile = false
		r.mu.Unlock()
		r.metrics.Claimed(claim.ClaimMillis, len(claim.Tasks), claim.TailRows, claim.Fallback)
		tasks := claim.Tasks
		if len(tasks) > free {
			r.log.Error("the claim returned more tasks than asked for; handing the extra ones back",
				"asked", free, "got", len(tasks))
			for i := free; i < len(tasks); i++ {
				t := tasks[i]
				go r.release(&t, "stale_claim")
			}
			tasks = tasks[:free]
		}
		r.releaseSlots(free - len(tasks))
		for i := range tasks {
			r.start(ctx, tasks[i], sent, received)
		}
		if len(tasks) == 0 && !r.wait(idle, stop, r.wake) {
			idle = min(idle*2, maxPoll)
		} else {
			idle = poll
		}
	}
}

// claimFailed handles a failed claim: the next claim reconciles; a replaced session stops the process.
func (r *Runner) claimFailed(ctx context.Context, err error, stop <-chan struct{}) (int, bool) {
	r.mu.Lock()
	r.reconcile = true
	r.mu.Unlock()
	p, isProblem := client.AsProblem(err)
	switch {
	case isProblem && p.Code == "SESSION_REPLACED":
		r.log.Error("this session was replaced by another process; stopping")
		return ExitReplaced, true
	case isProblem && p.Code == "SESSION_UNKNOWN":
		r.log.Warn("the session is unknown to the API; registering again")
		if code, ok := r.register(ctx, stop); !ok {
			return code, true
		}
	case isProblem && p.Status == 401:
		r.log.Warn("the worker credential was refused; retrying")
	default:
		r.log.Warn("claim failed", "error", err.Error())
	}
	return 0, false
}

// wait sleeps for idle, or until stop or wake; it reports whether it was woken.
func (r *Runner) wait(idle time.Duration, stop, wake <-chan struct{}) bool {
	select {
	case <-stop:
	case <-time.After(idle):
	case <-wake:
		return true
	}
	return false
}

func (r *Runner) releaseSlots(n int) {
	for i := 0; i < n; i++ {
		<-r.slots
	}
}

func (r *Runner) heldIDs() []string {
	ids := make([]string, 0, len(r.held))
	for id := range r.held {
		ids = append(ids, id)
	}
	return ids
}

// start runs one claimed task on its own goroutine. Every clock starts at the claim response's receipt and uses the
// remaining durations the server measured just before answering.
func (r *Runner) start(parent context.Context, task client.Task, sent, received time.Time) {
	heartbeat := time.Duration(r.session.HeartbeatMillis) * time.Millisecond
	ctx, cancel := context.WithCancelCause(parent)
	run := &running{task: task, cancel: cancel,
		giveUpAt: received.Add(time.Duration(task.LeaseRemainingMillis)*time.Millisecond - heartbeat)}
	deadline := received.Add(time.Duration(task.TimeoutRemainingMillis) * time.Millisecond)
	r.mu.Lock()
	r.held[task.TaskID] = run
	r.mu.Unlock()
	r.metrics.QueueWait(task.Handler, task.QueueWaitMillis)
	r.wg.Add(1)
	go func() {
		defer r.wg.Done()
		defer func() {
			r.mu.Lock()
			delete(r.held, task.TaskID)
			r.mu.Unlock()
			<-r.slots
		}()
		outcome := r.execute(ctx, run, deadline)
		r.metrics.TaskDuration(task.Handler, outcome, r.clock.Now().Sub(received))
		cancel(nil)
	}()
	_ = sent
}

// execute runs the attempt and records its outcome; it returns the outcome label of the Java worker's metric.
func (r *Runner) execute(ctx context.Context, run *running, deadline time.Time) string {
	task := &run.task
	if !r.clock.Now().Before(run.giveUpAt) {
		r.log.Warn("claim too old to start; handing it back", "task_id", task.TaskID, "task_key", task.TaskKey)
		r.release(task, "stale_claim")
		return "released"
	}
	run.log = r.newTaskLog(ctx, run, deadline)
	defer run.log.drop()
	h, ok := r.handlers[task.Handler]
	if !ok {
		return r.fail(run, "handler_error", fmt.Sprintf("no handler '%s' is registered on worker %s",
			task.Handler, r.WorkerID()))
	}
	fanIn := json.RawMessage("{}")
	if task.HasFanIn {
		read, err := r.withRetry(run, func(c context.Context) (any, error) { return r.api.FanInOf(c, task) })
		if err != nil {
			r.release(task, "fan_in_unavailable")
			return "released"
		}
		answer := read.(*client.FanIn)
		if answer.Result != "ok" {
			return r.lost(answer.Result)
		}
		fanIn = answer.FanIn
	}
	idem := ""
	if task.IdempotencyKey != nil {
		idem = *task.IdempotencyKey
	}
	hc := &handler.Context{TaskID: task.TaskID, RunID: task.RunID, TaskKey: task.TaskKey, Attempt: task.Attempt,
		IdempotencyKey: idem, Input: task.Input, Params: task.Params, FanIn: fanIn,
		Log: run.log.add}
	type result struct {
		output json.RawMessage
		err    error
	}
	done := make(chan result, 1)
	handlerCtx, cancelHandler := context.WithDeadline(ctx, deadline)
	defer cancelHandler()
	go func() {
		defer func() {
			if p := recover(); p != nil {
				done <- result{err: fmt.Errorf("handler panicked: %v", p)}
			}
		}()
		output, err := h(handlerCtx, hc)
		done <- result{output, err}
	}()
	tick := time.NewTicker(50 * time.Millisecond)
	defer tick.Stop()
	for {
		select {
		case res := <-done:
			if res.err != nil {
				if errors.Is(context.Cause(ctx), errShutdown) || errors.Is(context.Cause(ctx), errLost) ||
					errors.Is(context.Cause(ctx), errCancelled) || errors.Is(context.Cause(ctx), errGiveUp) {
					return r.stopped(run, context.Cause(ctx))
				}
				if errors.Is(res.err, context.DeadlineExceeded) || !r.clock.Now().Before(deadline) {
					return r.fail(run, "timeout", timeoutMessage(task))
				}
				return r.fail(run, "handler_error", res.err.Error())
			}
			return r.complete(run, res.output)
		case <-handlerCtx.Done():
			// Cancelled from outside (cause set on ctx), or the attempt's deadline passed.
			cause := context.Cause(ctx)
			var outcome string
			if cause == nil {
				outcome = r.fail(run, "timeout", timeoutMessage(task))
			} else {
				outcome = r.stopped(run, cause)
			}
			// The slot stays taken until the handler has really returned (the Java worker's rule).
			select {
			case <-done:
			case <-time.After(time.Second):
				r.log.Error("handler ignores cancellation; its slot stays taken until it returns",
					"task_id", task.TaskID, "task_key", task.TaskKey)
				<-done
			}
			return outcome
		case <-tick.C:
			if !r.clock.Now().Before(run.giveUp()) {
				r.log.Warn("lease not renewed in time; giving it up before it expires", "task_id", task.TaskID)
				run.cancel(errGiveUp)
			}
		}
	}
}

// timeoutMessage is the Java worker's and the API's message: the task's full timeout.
func timeoutMessage(task *client.Task) string {
	ms := task.TimeoutMillis
	if ms <= 0 {
		ms = task.TimeoutRemainingMillis
	}
	return fmt.Sprintf("attempt timed out after %d ms", ms)
}

// stopped is the outcome of a task stopped from outside: shutdown releases it, everything else drops it.
func (r *Runner) stopped(run *running, cause error) string {
	switch {
	case errors.Is(cause, errShutdown):
		run.log.flush()
		r.release(&run.task, "shutdown")
		return "released"
	case errors.Is(cause, errCancelled):
		r.log.Info("task cancelled; discarding its result", "task_id", run.task.TaskID)
		return "cancelled"
	default:
		r.log.Warn("lease lost; discarding the result", "task_id", run.task.TaskID, "reason", cause.Error())
		return "lost_lease"
	}
}

func (r *Runner) lost(result string) string {
	if result == "cancelled" {
		return "cancelled"
	}
	return "lost_lease"
}

// complete records a success, or a failure for an output the API cannot store.
func (r *Runner) complete(run *running, output json.RawMessage) string {
	if max := r.current().MaxOutputBytes; len(output) > 0 && max > 0 && len(output) > max-64*1024 {
		return r.fail(run, "handler_error", fmt.Sprintf("output could not be stored: it is larger than %d bytes",
			max-64*1024))
	}
	if containsNul(output) {
		return r.fail(run, "handler_error", "output could not be stored: it contains a NUL character (U+0000), "+
			"which the database cannot store; encode binary data (for example as base64)")
	}
	if len(output) == 0 || string(output) == "null" {
		output = nil
	}
	lines := run.log.finish()
	answer, err := r.withRetry(run, func(c context.Context) (any, error) {
		return r.api.Complete(c, &run.task, output, lines)
	})
	if err != nil {
		r.log.Warn("could not record the success before the lease ran out", "task_id", run.task.TaskID,
			"error", err.Error())
		return "lost_lease"
	}
	res := answer.(*client.Result)
	switch res.Result {
	case "succeeded":
		if !res.Replayed {
			r.metrics.Completion(res.RecordMillis)
		}
		if res.Readied > 0 {
			// The tasks are this worker's to claim, if it has a free slot, without waiting for the next poll.
			select {
			case r.wake <- struct{}{}:
			default:
			}
		}
		return "succeeded"
	case "retry_scheduled", "dead":
		return "failed"
	case "released":
		return "released"
	default:
		return r.lost(res.Result)
	}
}

// containsNul reports whether any string or member name of the JSON value holds U+0000.
func containsNul(output json.RawMessage) bool {
	if !bytes.Contains(output, []byte(`\u0000`)) {
		return false
	}
	var value any
	if json.Unmarshal(output, &value) != nil {
		return false
	}
	var walk func(any) bool
	walk = func(v any) bool {
		switch x := v.(type) {
		case string:
			return strings.ContainsRune(x, 0)
		case []any:
			for _, e := range x {
				if walk(e) {
					return true
				}
			}
		case map[string]any:
			for k, e := range x {
				if strings.ContainsRune(k, 0) || walk(e) {
					return true
				}
			}
		}
		return false
	}
	return walk(value)
}

func (r *Runner) fail(run *running, kind, message string) string {
	lines := run.log.finish()
	answer, err := r.withRetry(run, func(c context.Context) (any, error) {
		return r.api.Fail(c, &run.task, kind, message, lines)
	})
	if err != nil {
		r.log.Warn("could not record the failure before the lease ran out", "task_id", run.task.TaskID)
		return "lost_lease"
	}
	res := answer.(*client.Result)
	switch res.Result {
	case "retry_scheduled", "dead":
		if kind == "timeout" {
			return "timeout"
		}
		return "failed"
	case "released":
		return "released"
	default:
		return r.lost(res.Result)
	}
}

func (r *Runner) release(task *client.Task, reason string) {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	if _, err := r.api.Release(ctx, task, reason); err != nil {
		r.log.Warn("could not hand the task back; it waits for its lease to expire", "task_id", task.TaskID,
			"error", err.Error())
	}
}

// withRetry repeats a task call after errors that may pass (transport, 429, 5xx) until the task's give-up time.
func (r *Runner) withRetry(run *running, call func(context.Context) (any, error)) (any, error) {
	backoff := 100 * time.Millisecond
	for {
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		answer, err := call(ctx)
		cancel()
		if err == nil {
			return answer, nil
		}
		if p, ok := client.AsProblem(err); ok && !p.Retryable() && p.Status != 401 {
			return nil, err
		}
		wait := backoff + time.Duration(rand.Int64N(int64(backoff)/2+1))
		if r.clock.Now().Add(wait).After(run.giveUp()) {
			return nil, err
		}
		time.Sleep(wait)
		backoff = min(backoff*2, 2*time.Second)
	}
}

// heartbeats renews every held lease each heartbeat interval; an empty call keeps the session alive.
func (r *Runner) heartbeats(ctx context.Context, halt chan<- int) {
	interval := time.Duration(r.current().HeartbeatMillis) * time.Millisecond
	ticker := time.NewTicker(interval)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
		r.mu.Lock()
		leases := make([]client.Lease, 0, len(r.held))
		for _, run := range r.held {
			leases = append(leases, client.Lease{TaskID: run.task.TaskID, LeaseToken: run.task.LeaseToken})
		}
		r.mu.Unlock()
		started := r.clock.Now()
		callCtx, cancel := context.WithTimeout(ctx, interval)
		answer, err := r.api.Heartbeat(callCtx, leases)
		cancel()
		if err != nil {
			for range leases {
				r.metrics.Heartbeat("error")
			}
			if client.IsCode(err, "SESSION_UNKNOWN") {
				r.log.Warn("the session is unknown to the API at the heartbeat")
			}
			continue
		}
		for _, d := range answer.Directives {
			if d == "halt" {
				select {
				case halt <- ExitHalt:
				default:
				}
			}
		}
		for _, result := range answer.Leases {
			r.mu.Lock()
			run := r.held[result.TaskID]
			r.mu.Unlock()
			if run == nil {
				continue
			}
			switch result.Result {
			case "renewed":
				r.metrics.Heartbeat("ok")
				run.mu.Lock()
				run.giveUpAt = started.Add(time.Duration(result.LeaseRemainingMillis)*time.Millisecond - interval)
				run.mu.Unlock()
			case "cancelled":
				r.metrics.Heartbeat("lost")
				run.cancel(errCancelled)
			case "timeout":
				r.metrics.Heartbeat("lost")
				run.cancel(fmt.Errorf("%w: recorded by the API", errLost))
			default:
				r.metrics.Heartbeat("lost")
				run.cancel(errLost)
			}
		}
	}
}

// shutdown lets in-flight tasks finish within the grace period, then stops the rest, which are handed back.
func (r *Runner) shutdown() {
	done := make(chan struct{})
	go func() {
		r.wg.Wait()
		close(done)
	}()
	select {
	case <-done:
		return
	case <-time.After(r.settings.ShutdownGrace):
	}
	r.log.Warn("tasks still running after the shutdown grace; stopping and handing them back")
	r.mu.Lock()
	for _, run := range r.held {
		run.cancel(errShutdown)
	}
	r.mu.Unlock()
	select {
	case <-done:
	case <-time.After(10 * time.Second):
		r.log.Error("handlers ignore cancellation; exiting without them")
	}
}

// Abandon stops every task at once (a second signal); they are not handed back.
func (r *Runner) Abandon() {
	r.mu.Lock()
	defer r.mu.Unlock()
	for _, run := range r.held {
		run.cancel(errShutdown)
	}
}

func newUUID() string {
	var b [16]byte
	for i := range b {
		b[i] = byte(rand.Uint32())
	}
	b[6] = (b[6] & 0x0f) | 0x40
	b[8] = (b[8] & 0x3f) | 0x80
	h := fmt.Sprintf("%x", b[:])
	return strings.Join([]string{h[0:8], h[8:12], h[12:16], h[16:20], h[20:32]}, "-")
}
