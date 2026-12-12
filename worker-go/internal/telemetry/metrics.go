// Package telemetry holds the Go worker's metrics, exposed in the Prometheus text format with the Java worker's
// names, labels and histogram buckets (ADR 0012), plus worker_kind="go". It has no third-party dependency.
package telemetry

import (
	"fmt"
	"io"
	"math"
	"net/http"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
)

// MicrometerBuckets are Micrometer's percentile histogram buckets (PercentileHistogramBuckets, the subset from min to
// max inclusive) in seconds: the boundaries the Java worker's timers publish, so a histogram over both kinds merges
// by le.
func MicrometerBuckets(min, max time.Duration) []float64 {
	all := []int64{1, 2, 3}
	for exp := 2; exp < 64; exp += 2 {
		current := int64(1) << exp
		delta := current / 3
		next := (current << 2) - delta
		for current < next && current > 0 {
			all = append(all, current)
			current += delta
		}
	}
	var out []float64
	for _, ns := range all {
		if ns >= min.Nanoseconds() && ns <= max.Nanoseconds() {
			out = append(out, float64(ns)/1e9)
		}
	}
	return out
}

type series struct {
	labels  string
	value   float64
	buckets []float64
	counts  []uint64
	sum     float64
	count   uint64
}

type family struct {
	name, help, kind string
	bounds           []float64
	series           map[string]*series
}

// Registry is a small Prometheus registry.
type Registry struct {
	mu       sync.Mutex
	common   string
	families map[string]*family
	gauges   map[string]func() float64
}

// NewRegistry returns a registry whose every series carries workerID and worker_kind="go".
func NewRegistry(workerID string) *Registry {
	return &Registry{common: label("worker_id", workerID) + "," + label("worker_kind", "go"),
		families: map[string]*family{}, gauges: map[string]func() float64{}}
}

// SetWorkerID changes the worker_id label (known after the session registered).
func (r *Registry) SetWorkerID(workerID string) {
	r.mu.Lock()
	r.common = label("worker_id", workerID) + "," + label("worker_kind", "go")
	r.mu.Unlock()
}

func label(k, v string) string {
	v = strings.NewReplacer(`\`, `\\`, `"`, `\"`, "\n", `\n`).Replace(v)
	return k + `="` + v + `"`
}

func labels(kv ...string) string {
	parts := make([]string, 0, len(kv)/2)
	for i := 0; i+1 < len(kv); i += 2 {
		parts = append(parts, label(kv[i], kv[i+1]))
	}
	return strings.Join(parts, ",")
}

func (r *Registry) family(name, help, kind string, bounds []float64) *family {
	f := r.families[name]
	if f == nil {
		f = &family{name: name, help: help, kind: kind, bounds: bounds, series: map[string]*series{}}
		r.families[name] = f
	}
	return f
}

// Count adds n to a counter.
func (r *Registry) Count(name, help string, n float64, kv ...string) {
	r.mu.Lock()
	defer r.mu.Unlock()
	f := r.family(name, help, "counter", nil)
	key := labels(kv...)
	s := f.series[key]
	if s == nil {
		s = &series{labels: key}
		f.series[key] = s
	}
	s.value += n
}

// Observe records a value (seconds) in a histogram.
func (r *Registry) Observe(name, help string, bounds []float64, seconds float64, kv ...string) {
	r.mu.Lock()
	defer r.mu.Unlock()
	f := r.family(name, help, "histogram", bounds)
	key := labels(kv...)
	s := f.series[key]
	if s == nil {
		s = &series{labels: key, buckets: f.bounds, counts: make([]uint64, len(f.bounds))}
		f.series[key] = s
	}
	for i, b := range s.buckets {
		if seconds <= b {
			s.counts[i]++
		}
	}
	s.sum += seconds
	s.count++
}

// Gauge registers a gauge read on every scrape.
func (r *Registry) Gauge(name string, read func() float64) {
	r.mu.Lock()
	r.gauges[name] = read
	r.mu.Unlock()
}

func join(common, own string) string {
	if own == "" {
		return "{" + common + "}"
	}
	return "{" + common + "," + own + "}"
}

func format(v float64) string {
	if math.IsInf(v, 1) {
		return "+Inf"
	}
	return strconv.FormatFloat(v, 'g', -1, 64)
}

// Write writes the exposition.
func (r *Registry) Write(w io.Writer) {
	r.mu.Lock()
	defer r.mu.Unlock()
	names := make([]string, 0, len(r.families))
	for n := range r.families {
		names = append(names, n)
	}
	sort.Strings(names)
	for _, n := range names {
		f := r.families[n]
		fmt.Fprintf(w, "# HELP %s %s\n# TYPE %s %s\n", f.name, f.help, f.name, f.kind)
		keys := make([]string, 0, len(f.series))
		for k := range f.series {
			keys = append(keys, k)
		}
		sort.Strings(keys)
		for _, k := range keys {
			s := f.series[k]
			if f.kind == "counter" {
				fmt.Fprintf(w, "%s%s %s\n", f.name, join(r.common, s.labels), format(s.value))
				continue
			}
			for i, b := range s.buckets {
				fmt.Fprintf(w, "%s_bucket%s %d\n", f.name, join(r.common, joinLabels(s.labels, label("le", format(b)))), s.counts[i])
			}
			fmt.Fprintf(w, "%s_bucket%s %d\n", f.name, join(r.common, joinLabels(s.labels, label("le", "+Inf"))), s.count)
			fmt.Fprintf(w, "%s_count%s %d\n", f.name, join(r.common, s.labels), s.count)
			fmt.Fprintf(w, "%s_sum%s %s\n", f.name, join(r.common, s.labels), format(s.sum))
		}
	}
	gauges := make([]string, 0, len(r.gauges))
	for n := range r.gauges {
		gauges = append(gauges, n)
	}
	sort.Strings(gauges)
	for _, n := range gauges {
		fmt.Fprintf(w, "# TYPE %s gauge\n%s%s %s\n", n, n, join(r.common, ""), format(r.gauges[n]()))
	}
}

func joinLabels(a, b string) string {
	if a == "" {
		return b
	}
	return a + "," + b
}

// Handler serves /metrics and /healthz.
func (r *Registry) Handler(healthy func() bool) http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("/metrics", func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "text/plain; version=0.0.4; charset=utf-8")
		r.Write(w)
	})
	mux.HandleFunc("/healthz", func(w http.ResponseWriter, _ *http.Request) {
		if !healthy() {
			w.WriteHeader(http.StatusServiceUnavailable)
			_, _ = io.WriteString(w, "starting\n")
			return
		}
		_, _ = io.WriteString(w, "ok\n")
	})
	return mux
}

// Metric names and buckets of the Java worker (WorkerTelemetry).
var (
	ClaimBuckets    = MicrometerBuckets(time.Millisecond, 10*time.Second)
	DurationBuckets = MicrometerBuckets(time.Millisecond, 10*time.Minute)
)

// Worker records the Java worker's meters.
type Worker struct{ R *Registry }

func (m Worker) Claimed(claimMillis []int64, tasks, tailRows int, fallback bool) {
	for _, ms := range claimMillis {
		m.R.Observe("flowyard_claim_duration_seconds", "Latency of the claim statement", ClaimBuckets, float64(ms)/1000)
	}
	m.R.Count("flowyard_claimed_tasks_total", "Tasks claimed by this worker", float64(tasks))
	if tailRows > 0 {
		m.R.Count("flowyard_claim_tail_rows_total", "Tasks a fair claim took from its tail", float64(tailRows))
	}
	if fallback {
		m.R.Count("flowyard_claim_fallbacks_total", "Fair claims followed by a plain claim", 1)
	}
}

func (m Worker) Heartbeat(result string) {
	m.R.Count("flowyard_heartbeats_total", "Lease renewals by result", 1, "result", result)
}

func (m Worker) Completion(recordMillis int64) {
	m.R.Observe("flowyard_task_completion_seconds", "Latency of recording a successful attempt", ClaimBuckets,
		float64(recordMillis)/1000)
}

func (m Worker) QueueWait(handler string, millis int64) {
	m.R.Observe("flowyard_task_queue_wait_seconds", "Time a task was claimable before it was claimed",
		DurationBuckets, float64(millis)/1000, "handler", handler)
}

func (m Worker) TaskDuration(handler, outcome string, d time.Duration) {
	m.R.Observe("flowyard_task_duration_seconds", "Duration of a task attempt from its claim to its outcome",
		DurationBuckets, d.Seconds(), "handler", handler, "outcome", outcome)
}
