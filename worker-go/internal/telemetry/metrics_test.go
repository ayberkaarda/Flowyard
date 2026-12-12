package telemetry

import (
	"strings"
	"testing"
	"time"
)

func TestMicrometerBucketsStartAtTheMinimumAndStayWithinTheMaximum(t *testing.T) {
	b := MicrometerBuckets(time.Millisecond, 10*time.Second)
	if len(b) == 0 || b[0] < 0.001 || b[len(b)-1] > 10 {
		t.Fatalf("buckets %v", b)
	}
	for i := 1; i < len(b); i++ {
		if b[i] <= b[i-1] {
			t.Fatalf("buckets not increasing at %d: %v", i, b)
		}
	}
}

func TestExpositionCarriesWorkerIdAndKind(t *testing.T) {
	r := NewRegistry("pool:w1")
	m := Worker{R: r}
	m.Heartbeat("ok")
	m.Claimed([]int64{3, 1}, 2, 1, true)
	r.Gauge("flowyard_worker_slots_busy", func() float64 { return 2 })
	var out strings.Builder
	r.Write(&out)
	text := out.String()
	for _, want := range []string{`flowyard_heartbeats_total{worker_id="pool:w1",worker_kind="go",result="ok"} 1`,
		`flowyard_claimed_tasks_total{worker_id="pool:w1",worker_kind="go"} 2`,
		`flowyard_claim_duration_seconds_count{worker_id="pool:w1",worker_kind="go"} 2`,
		`flowyard_claim_fallbacks_total`, `flowyard_worker_slots_busy{worker_id="pool:w1",worker_kind="go"} 2`} {
		if !strings.Contains(text, want) {
			t.Errorf("missing %s in\n%s", want, text)
		}
	}
}
