package runner

import (
	"context"
	"errors"
	"math/rand/v2"
	"net/http"
	"sync"
	"time"

	"flowyard/worker-go/internal/client"
)

// Timing of the task log (ADR 0012, deviation 29).
const (
	// firstFlush is when the first lines of a task are sent: soon enough to watch a task that has just started, late
	// enough that a short one sends its lines with its outcome only.
	firstFlush = 50 * time.Millisecond
	// flushInterval is the time between two flushes; flushLines buffered lines cause one earlier.
	flushInterval = time.Second
	flushLines    = 50
	// logWindow is how long a batch may take with all its repeats while the handler runs.
	logWindow = 5 * time.Second
	// closeWindow is how long the batch in flight and the lines that do not fit into the outcome call may hold up the
	// end of a task together.
	closeWindow = time.Second
	// deadlineMargin is kept free of log calls before the attempt's deadline: the outcome must arrive before it.
	deadlineMargin = 250 * time.Millisecond
	// logCallTimeout ends one call of a numbered batch while there is still time to repeat it.
	logCallTimeout = 3 * time.Second
	// maxBuffered lines wait at most; later ones are dropped until the API has taken some.
	maxBuffered = 10000
)

// Reasons for lines that are not sent.
var (
	errTaskOver   = errors.New("task over")
	errNoTime     = errors.New("no time left to send them")
	errBufferFull = errors.New("the handler logs faster than the API takes the lines")
)

// taskLog sends one task's log lines. Handlers append to it from any goroutine; one goroutine of its own sends the
// batches one after the other, so a slow or repeated call never holds up the task's supervisor, and the lines keep
// their order.
type taskLog struct {
	runner   *Runner
	run      *running
	deadline time.Time
	ctx      context.Context
	abort    context.CancelCauseFunc
	// full is signalled when flushLines lines wait, closing is closed when no more lines are accepted, and closed when
	// the goroutine has ended.
	full, closing, closed chan struct{}

	mu    sync.Mutex
	lines []client.LogLine
	// ignored counts the lines the full buffer did not take since the last report.
	ignored int
	// over: no more lines are accepted, because the task has ended or its log budget is used up.
	over bool
	// closeBy ends every log call once closing is closed; keep is the number of lines left for the outcome call then.
	closeBy time.Time
	keep    int

	// seq is the number of the last numbered batch; only the sending goroutine uses it.
	seq int
}

// newTaskLog starts the sender for an attempt that ends at deadline. It stops when ctx ends, because the task is then no
// longer this worker's; after a shutdown it still is, until it is handed back.
func (r *Runner) newTaskLog(ctx context.Context, run *running, deadline time.Time) *taskLog {
	l := &taskLog{runner: r, run: run, deadline: deadline, full: make(chan struct{}, 1),
		closing: make(chan struct{}), closed: make(chan struct{})}
	l.ctx, l.abort = context.WithCancelCause(context.Background())
	unlink := context.AfterFunc(ctx, func() {
		if cause := context.Cause(ctx); !errors.Is(cause, errShutdown) {
			l.abort(cause)
		}
	})
	go func() {
		defer close(l.closed)
		defer unlink()
		l.send()
	}()
	return l
}

// add buffers a line; it never waits for the API. Lines of a handler that goes on after its task is over are ignored,
// and so are those that find the buffer full.
func (l *taskLog) add(level, message string) {
	if max := l.runner.current().MaxLogMessageChars; max > 0 && len(message) > max {
		if runes := []rune(message); len(runes) > max {
			message = string(runes[:max])
		}
	}
	l.mu.Lock()
	defer l.mu.Unlock()
	if l.over || l.ctx.Err() != nil {
		return
	}
	if len(l.lines) >= maxBuffered {
		l.ignored++
		return
	}
	l.lines = append(l.lines, client.LogLine{Level: level, Message: message})
	if len(l.lines) >= flushLines {
		select {
		case l.full <- struct{}{}:
		default:
		}
	}
}

// finish waits for the batch in flight, sends what does not fit into an outcome call and returns the rest for it.
// Nothing is sent afterwards: once the lines of an outcome are stored the API drops every batch of the lease.
func (l *taskLog) finish() []client.LogLine {
	return l.end(l.runner.current().MaxLogLinesPerCall)
}

// flush sends every line, for a task that is handed back: a release carries none.
func (l *taskLog) flush() {
	l.end(0)
}

// end sends all but the last keep lines, for at most closeWindow, and returns those.
func (l *taskLog) end(keep int) []client.LogLine {
	l.close(keep)
	late := time.AfterFunc(closeWindow, func() { l.abort(errNoTime) })
	<-l.closed
	late.Stop()
	if surplus := l.buffered() - keep; surplus > 0 {
		l.take(surplus)
		l.dropped(surplus, errNoTime)
	}
	l.reportIgnored()
	return l.take(keep)
}

// drop ends the sender without sending what is left; the batch in flight is given up.
func (l *taskLog) drop() {
	l.abort(errTaskOver)
	l.close(0)
	<-l.closed
}

func (l *taskLog) close(keep int) {
	l.mu.Lock()
	defer l.mu.Unlock()
	select {
	case <-l.closing:
	default:
		l.over, l.keep, l.closeBy = true, keep, l.runner.clock.Now().Add(closeWindow)
		close(l.closing)
	}
}

// take removes the oldest lines from the buffer, at most max of them.
func (l *taskLog) take(max int) []client.LogLine {
	l.mu.Lock()
	defer l.mu.Unlock()
	n := min(len(l.lines), max)
	out := append([]client.LogLine(nil), l.lines[:n]...)
	l.lines = l.lines[n:]
	return out
}

func (l *taskLog) buffered() int {
	l.mu.Lock()
	defer l.mu.Unlock()
	return len(l.lines)
}

// latest is end, or the earlier time at which log calls must stop: the task's give-up time, shortly before the
// attempt's deadline, or the end of the close window.
func (l *taskLog) latest(end time.Time) time.Time {
	l.mu.Lock()
	closeBy := l.closeBy
	l.mu.Unlock()
	for _, t := range []time.Time{l.run.giveUp(), l.deadline.Add(-deadlineMargin), closeBy} {
		if !t.IsZero() && t.Before(end) {
			end = t
		}
	}
	return end
}

func (l *taskLog) send() {
	timer := time.NewTimer(firstFlush)
	defer timer.Stop()
	for {
		select {
		case <-l.closing:
			l.sendAllBut(l.keep)
			return
		case <-l.ctx.Done():
			return
		case <-timer.C:
		case <-l.full:
		}
		// The select picks any case that is ready: a task that has ended decides what is left for its outcome.
		select {
		case <-l.closing:
			l.sendAllBut(l.keep)
			return
		default:
		}
		if l.sendAllBut(0) {
			l.sendAllBut(l.keep)
			return
		}
		l.reportIgnored()
		timer.Reset(flushInterval)
	}
}

// sendAllBut sends the buffered lines except the last keep ones, as long as there is time; what it leaves goes with the
// outcome. It reports whether the task began to close meanwhile: then the caller decides again what to keep.
func (l *taskLog) sendAllBut(keep int) bool {
	r := l.runner
	closing := l.closing
	select {
	case <-closing:
		closing = nil
	default:
	}
	for l.ctx.Err() == nil {
		end := r.clock.Now().Add(r.logWindow)
		surplus := l.buffered() - keep
		if surplus <= 0 || !r.clock.Now().Before(l.latest(end)) {
			return false
		}
		l.write(l.take(min(surplus, r.current().MaxLogLinesPerCall)), end)
		select {
		case <-closing:
			return true
		default:
		}
	}
	return false
}

// write sends one batch. While the API recognises numbered batches, a batch is repeated with the same number and the
// same lines after errors that may pass, until end or latest; without a number it is sent once, since a repeat could
// store it twice.
func (l *taskLog) write(batch []client.LogLine, end time.Time) {
	r := l.runner
	seq := 0
	if r.logSeq.Load() {
		l.seq++
		seq = l.seq
	}
	// unclear: an earlier call may have stored the lines. refused: the API did not take the batch with its number.
	unclear, refused := false, false
	backoff := 100 * time.Millisecond
	for {
		left := l.latest(end).Sub(r.clock.Now())
		if left <= 0 {
			l.dropped(len(batch), errNoTime)
			return
		}
		if seq > 0 {
			left = min(left, logCallTimeout)
		}
		ctx, cancel := context.WithTimeout(l.ctx, left)
		answer, err := r.api.Logs(ctx, &l.run.task, seq, batch)
		cancel()
		if err == nil {
			if refused {
				// The number was the reason: a replica older than the one that registered this session.
				r.logSeq.Store(false)
				r.log.Info("the API does not know numbered log batches; they are no longer repeated until the next " +
					"registration")
			}
			if answer.Result == "budget_exhausted" {
				l.stop()
			}
			return
		}
		p, isProblem := client.AsProblem(err)
		if seq > 0 && !unclear && isProblem && p.Status == http.StatusBadRequest && p.Code == "INVALID_REQUEST" {
			seq, refused = 0, true
			continue
		}
		if seq == 0 || isProblem && !p.Retryable() {
			l.dropped(len(batch), err)
			return
		}
		unclear = unclear || !isProblem || p.Status != http.StatusTooManyRequests
		wait := backoff + time.Duration(rand.Int64N(int64(backoff)/2+1))
		if isProblem {
			wait = max(wait, time.Duration(p.RetryAfterMillis)*time.Millisecond)
		}
		if !l.sleep(wait, end) {
			l.dropped(len(batch), err)
			return
		}
		backoff = min(backoff*2, 2*time.Second)
	}
}

// sleep waits before a repeat; it returns false, at once, when no time would be left for it.
func (l *taskLog) sleep(wait time.Duration, end time.Time) bool {
	next := l.runner.clock.Now().Add(wait)
	timer := time.NewTimer(wait)
	defer timer.Stop()
	closing := l.closing
	for next.Before(l.latest(end)) {
		select {
		case <-l.ctx.Done():
			return false
		case <-timer.C:
			return true
		case <-closing:
			// Less time is left now.
			closing = nil
		}
	}
	return false
}

// stop ends the log of a task whose budget is used up: the API has written a line that says so and takes no more.
func (l *taskLog) stop() {
	l.mu.Lock()
	defer l.mu.Unlock()
	l.over, l.lines = true, nil
}

func (l *taskLog) reportIgnored() {
	l.mu.Lock()
	n := l.ignored
	l.ignored = 0
	l.mu.Unlock()
	if n > 0 {
		l.dropped(n, errBufferFull)
	}
}

// dropped reports lines that could not be written; those of a task that is no longer this worker's are no loss.
func (l *taskLog) dropped(lines int, err error) {
	level := l.runner.log.Warn
	if l.ctx.Err() != nil && !errors.Is(context.Cause(l.ctx), errNoTime) {
		level = l.runner.log.Debug
	}
	level("dropped task log lines", "task_id", l.run.task.TaskID, "lines", lines, "error", err.Error())
}
