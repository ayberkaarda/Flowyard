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
	// logWindow is how long a batch may take with all its repeats, and how long lines that do not fit into the outcome
	// call may hold it up.
	logWindow = 5 * time.Second
	// logCallTimeout ends one call of a numbered batch while there is still time to repeat it.
	logCallTimeout = 3 * time.Second
)

// errTaskOver ends the log calls of a task whose outcome is decided.
var errTaskOver = errors.New("task over")

// taskLog sends one task's log lines. Handlers append to it from any goroutine; one goroutine of its own sends the
// batches one after the other, so a slow or repeated call never holds up the task's supervisor, and the lines keep
// their order.
type taskLog struct {
	runner *Runner
	run    *running
	ctx    context.Context
	abort  context.CancelCauseFunc
	// full is signalled when flushLines lines wait, closing is closed when the handler is done, and closed when the
	// goroutine has ended.
	full, closing, closed chan struct{}
	closeOnce             sync.Once

	mu    sync.Mutex
	lines []client.LogLine

	// seq is the number of the last numbered batch; only the sending goroutine uses it.
	seq int
}

// newTaskLog starts the sender; it stops when ctx ends, because the task is then no longer this worker's.
func (r *Runner) newTaskLog(ctx context.Context, run *running) *taskLog {
	l := &taskLog{runner: r, run: run, full: make(chan struct{}, 1), closing: make(chan struct{}),
		closed: make(chan struct{})}
	l.ctx, l.abort = context.WithCancelCause(ctx)
	go func() {
		defer close(l.closed)
		l.send()
	}()
	return l
}

// add buffers a line; it never waits for the API. Lines of a handler that goes on after its task is over are ignored.
func (l *taskLog) add(level, message string) {
	select {
	case <-l.closing:
		return
	default:
	}
	l.mu.Lock()
	l.lines = append(l.lines, client.LogLine{Level: level, Message: message})
	full := len(l.lines) >= flushLines
	l.mu.Unlock()
	if full {
		select {
		case l.full <- struct{}{}:
		default:
		}
	}
}

// finish waits for the batch in flight, sends what does not fit into an outcome call and returns the rest for it.
// Nothing is sent afterwards: once the lines of an outcome are stored the API drops every batch of the lease.
func (l *taskLog) finish() []client.LogLine {
	l.closeOnce.Do(func() { close(l.closing) })
	<-l.closed
	session := l.runner.current()
	return trimLines(l.take(session.MaxLogLinesPerCall), session.MaxLogMessageChars)
}

// drop ends the sender without sending what is left; the batch in flight is given up.
func (l *taskLog) drop() {
	l.abort(errTaskOver)
	l.closeOnce.Do(func() { close(l.closing) })
	<-l.closed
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

func (l *taskLog) send() {
	timer := time.NewTimer(firstFlush)
	defer timer.Stop()
	for {
		select {
		case <-l.closing:
			l.sendSurplus()
			return
		case <-l.ctx.Done():
			return
		case <-timer.C:
		case <-l.full:
		}
		session := l.runner.current()
		for l.ctx.Err() == nil {
			batch := l.take(session.MaxLogLinesPerCall)
			if len(batch) == 0 {
				break
			}
			l.write(trimLines(batch, session.MaxLogMessageChars), l.runner.clock.Now().Add(l.runner.logWindow))
			select {
			case <-l.closing:
				l.sendSurplus()
				return
			default:
			}
		}
		timer.Reset(flushInterval)
	}
}

// sendSurplus sends the lines that do not fit into the outcome call, for at most one window in all.
func (l *taskLog) sendSurplus() {
	session := l.runner.current()
	end := l.runner.clock.Now().Add(l.runner.logWindow)
	for l.ctx.Err() == nil {
		surplus := l.buffered() - session.MaxLogLinesPerCall
		if surplus <= 0 {
			return
		}
		if !l.runner.clock.Now().Before(end) {
			l.take(surplus)
			l.dropped(surplus, errors.New("the outcome could not wait any longer"))
			return
		}
		l.write(trimLines(l.take(min(surplus, session.MaxLogLinesPerCall)), session.MaxLogMessageChars), end)
	}
}

// write sends one batch. While the API recognises numbered batches, a batch is repeated with the same number and the
// same lines after errors that may pass, until end or the task's give-up time; without a number it is sent once, since
// a repeat could store it twice.
func (l *taskLog) write(batch []client.LogLine, end time.Time) {
	r := l.runner
	seq := 0
	if r.logSeq.Load() {
		l.seq++
		seq = l.seq
	}
	// unclear: an earlier call may have stored the lines.
	unclear := false
	backoff := 100 * time.Millisecond
	for {
		if !r.clock.Now().Before(l.run.giveUp()) {
			l.dropped(len(batch), errGiveUp)
			return
		}
		ctx, cancel := context.WithTimeout(l.ctx, l.callTimeout(seq, end))
		_, err := r.api.Logs(ctx, &l.run.task, seq, batch)
		cancel()
		if err == nil {
			return
		}
		p, isProblem := client.AsProblem(err)
		if seq > 0 && isProblem && p.Status == http.StatusBadRequest && p.Code == "INVALID_REQUEST" {
			// A replica that is older than the one that registered this session does not know the member.
			r.logSeq.Store(false)
			r.log.Info("the API refused a numbered log batch; log batches are no longer repeated until the next " +
				"registration")
			if unclear {
				l.dropped(len(batch), err)
				return
			}
			seq = 0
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
		if next := r.clock.Now().Add(wait); !next.Before(end) || !next.Before(l.run.giveUp()) {
			l.dropped(len(batch), err)
			return
		}
		select {
		case <-l.ctx.Done():
			l.dropped(len(batch), context.Cause(l.ctx))
			return
		case <-time.After(wait):
		}
		backoff = min(backoff*2, 2*time.Second)
	}
}

// callTimeout is the time one call may take: never past end or the task's give-up time.
func (l *taskLog) callTimeout(seq int, end time.Time) time.Duration {
	if giveUp := l.run.giveUp(); giveUp.Before(end) {
		end = giveUp
	}
	left := end.Sub(l.runner.clock.Now())
	if seq > 0 {
		left = min(left, logCallTimeout)
	}
	return left
}

// dropped reports lines that could not be written; those of a task that is no longer this worker's are no loss.
func (l *taskLog) dropped(lines int, err error) {
	level := l.runner.log.Warn
	if l.ctx.Err() != nil {
		level = l.runner.log.Debug
	}
	level("dropped task log lines", "task_id", l.run.task.TaskID, "lines", lines, "error", err.Error())
}

func trimLines(lines []client.LogLine, max int) []client.LogLine {
	for i := range lines {
		if max > 0 && len([]rune(lines[i].Message)) > max {
			lines[i].Message = string([]rune(lines[i].Message)[:max])
		}
	}
	return lines
}
