package runner

import (
	"context"
	"encoding/json"
	"testing"
	"time"

	"flowyard/worker-go/internal/client"
	"flowyard/worker-go/internal/handler"
)

// idleAPI answers with a poll interval no test waits for, so every further claim was woken.
func idleAPI(tasks ...client.Task) *fakeAPI {
	s := session()
	s.PollMillis, s.MaxPollMillis = 60000, 60000
	return &fakeAPI{session: s, tasks: tasks}
}

func claimsOf(api *fakeAPI, n int) func() bool {
	return func() bool { return len(api.snapshot().claims) >= n }
}

// staysAt fails when the API sees more than n claims within a moment.
func staysAt(t *testing.T, api *fakeAPI, n int) {
	t.Helper()
	time.Sleep(300 * time.Millisecond)
	if got := len(api.snapshot().claims); got != n {
		t.Fatalf("%d claims, want %d", got, n)
	}
}

// gated is a handler that returns once its task's gate is closed.
func gated(gates map[string]chan struct{}) handler.Handler {
	return func(ctx context.Context, c *handler.Context) (json.RawMessage, error) {
		select {
		case <-gates[c.TaskID]:
		case <-ctx.Done():
		}
		return nil, ctx.Err()
	}
}

func TestASuccessThatMadeTasksClaimableEndsTheIdleWait(t *testing.T) {
	api := idleAPI(task("parent", "gated", `1`, 600, 60000))
	api.onComplete = func(done *client.Task) *client.Result {
		if done.TaskID != "parent" {
			return &client.Result{Result: "succeeded"}
		}
		api.tasks = append(api.tasks, task("child", "echo", `1`, 600, 60000))
		return &client.Result{Result: "succeeded", Readied: 1}
	}
	gate := make(chan struct{})
	r := newRunner(api, time.Second)
	r.handlers["gated"] = gated(map[string]chan struct{}{"parent": gate})
	started(t, r)
	// The first claim returns the parent, the second nothing: the loop is idle.
	waitFor(t, claimsOf(api, 2))
	staysAt(t, api, 2)
	close(gate)
	waitFor(t, func() bool { return len(api.snapshot().completes) == 2 })
	// One claim for the child, and one that finds nothing.
	staysAt(t, api, 4)
}

func TestASuccessThatMadeNothingClaimableCostsNoClaim(t *testing.T) {
	answers := map[string]*client.Result{
		"none":     {Result: "succeeded"},
		"replayed": {Result: "succeeded", Replayed: true},
	}
	gates := map[string]chan struct{}{"none": make(chan struct{}), "replayed": make(chan struct{})}
	api := idleAPI(task("none", "gated", `1`, 600, 60000), task("replayed", "gated", `1`, 600, 60000))
	api.onComplete = func(done *client.Task) *client.Result { return answers[done.TaskID] }
	r := newRunner(api, time.Second)
	r.handlers["gated"] = gated(gates)
	started(t, r)
	waitFor(t, claimsOf(api, 2))
	close(gates["none"])
	close(gates["replayed"])
	waitFor(t, func() bool { return len(api.snapshot().completes) == 2 })
	staysAt(t, api, 2)
}

func TestSignalsDuringAClaimCostOneMoreClaim(t *testing.T) {
	gates := map[string]chan struct{}{"a": make(chan struct{}), "b": make(chan struct{}), "c": make(chan struct{})}
	api := idleAPI(task("a", "gated", `1`, 600, 60000), task("b", "gated", `1`, 600, 60000),
		task("c", "gated", `1`, 600, 60000))
	api.onComplete = func(*client.Task) *client.Result { return &client.Result{Result: "succeeded", Readied: 2} }
	inClaim, answer := make(chan struct{}), make(chan struct{})
	api.onClaim = func(n int) {
		if n == 2 {
			close(inClaim)
			<-answer
		}
	}
	r := newRunner(api, time.Second)
	r.handlers["gated"] = gated(gates)
	started(t, r)
	<-inClaim
	for _, gate := range gates {
		close(gate)
	}
	waitFor(t, func() bool { return len(api.snapshot().completes) == 3 })
	// Let the three outcomes be read before the claim in flight, which is empty, is answered.
	time.Sleep(50 * time.Millisecond)
	close(answer)
	waitFor(t, claimsOf(api, 3))
	staysAt(t, api, 3)
}

func TestAFailedClaimBacksOffEvenWhenASuccessMadeTasksClaimable(t *testing.T) {
	gate := make(chan struct{})
	api := idleAPI(task("a", "gated", `1`, 600, 60000))
	api.claimErrs = []error{nil, &client.Problem{Status: 429, Code: "RATE_LIMITED"}}
	api.onComplete = func(*client.Task) *client.Result { return &client.Result{Result: "succeeded", Readied: 1} }
	r := newRunner(api, time.Second)
	r.handlers["gated"] = gated(map[string]chan struct{}{"a": gate})
	started(t, r)
	waitFor(t, claimsOf(api, 2))
	close(gate)
	waitFor(t, completed(api))
	staysAt(t, api, 2)
}

func TestASignalBeforeAClaimIsSpentByIt(t *testing.T) {
	gate := make(chan struct{})
	api := idleAPI(task("a", "gated", `1`, 600, 60000))
	api.onComplete = func(*client.Task) *client.Result { return &client.Result{Result: "succeeded", Readied: 1} }
	r := newRunner(api, time.Second)
	// With one slot the loop waits for it, and claims once the success is recorded: another worker was faster.
	r.slots = make(chan struct{}, 1)
	r.settings.Concurrency = 1
	r.handlers["gated"] = gated(map[string]chan struct{}{"a": gate})
	started(t, r)
	waitFor(t, claimsOf(api, 1))
	close(gate)
	waitFor(t, claimsOf(api, 2))
	staysAt(t, api, 2)
}
