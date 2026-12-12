// Package handler holds the Go worker's handlers: echo, sleep, fail.randomly and collect, with the Java handlers'
// behaviour and messages (ADR 0012; pinned by the shared vectors under conformance/handlers). Errors carry the
// message only; the Java worker prefixes its exception type, which the vectors ignore.
package handler

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"math/rand/v2"
	"strconv"
	"strings"
	"sync"
	"time"
)

// Context is what a handler may use for one attempt.
type Context struct {
	TaskID         string
	RunID          string
	TaskKey        string
	Attempt        int
	IdempotencyKey string
	Input          json.RawMessage
	Params         json.RawMessage
	// FanIn is a join's fan-in (an empty object for every other task), members in the API's order.
	FanIn json.RawMessage
	Log   func(level, message string)
}

// Handler runs one attempt. A nil output stores no output. ctx is cancelled on a lost lease, a timeout, a
// cancellation or shutdown; a handler that ignores it keeps its slot until it returns.
type Handler func(ctx context.Context, c *Context) (json.RawMessage, error)

// Registry maps handler names to handlers.
type Registry map[string]Handler

// Names lists the registered handler names.
func (r Registry) Names() []string {
	out := make([]string, 0, len(r))
	for name := range r {
		out = append(out, name)
	}
	return out
}

// Builtins returns the four handlers of the Go worker; seed makes fail.randomly reproducible.
func Builtins(seed *int64) Registry {
	var src *rand.Rand
	if seed != nil {
		src = rand.New(rand.NewPCG(uint64(*seed), uint64(*seed)))
	} else {
		src = rand.New(rand.NewPCG(rand.Uint64(), rand.Uint64()))
	}
	fr := &failRandomly{random: src}
	return Registry{
		"echo":          Echo,
		"sleep":         Sleep,
		"fail.randomly": fr.handle,
		"collect":       Collect,
	}
}

// Echo returns the input unchanged, every literal exactly.
func Echo(_ context.Context, c *Context) (json.RawMessage, error) {
	c.Log("INFO", "echo")
	if len(c.Input) == 0 {
		return json.RawMessage("null"), nil
	}
	return c.Input, nil
}

// MaxSleepMillis is the largest input.millis of sleep.
const MaxSleepMillis = 3_600_000

// Sleep waits input.millis milliseconds (an integer from 0 to 3,600,000); output {"sleptMillis": n}.
func Sleep(ctx context.Context, c *Context) (json.RawMessage, error) {
	millis, ok := integerMember(c.Input, "millis")
	if !ok {
		return nil, errors.New("sleep needs an integer input.millis")
	}
	if millis < 0 || millis > MaxSleepMillis {
		return nil, fmt.Errorf("sleep input.millis must be between 0 and %d", MaxSleepMillis)
	}
	c.Log("INFO", fmt.Sprintf("sleeping %d ms", millis))
	timer := time.NewTimer(time.Duration(millis) * time.Millisecond)
	defer timer.Stop()
	select {
	case <-timer.C:
		return json.RawMessage(fmt.Sprintf(`{"sleptMillis":%d}`, millis)), nil
	case <-ctx.Done():
		return nil, ctx.Err()
	}
}

type failRandomly struct {
	mu     sync.Mutex
	random *rand.Rand
}

// handle fails with probability input.p (a number from 0 to 1, default 0.5); otherwise {"failed": false}.
func (f *failRandomly) handle(_ context.Context, c *Context) (json.RawMessage, error) {
	p := 0.5
	if raw, present := member(c.Input, "p"); present && string(raw) != "null" {
		number, ok := numberValue(raw)
		if !ok {
			return nil, errors.New("fail.randomly input.p must be a number")
		}
		p = number
	}
	if p < 0.0 || p > 1.0 {
		return nil, errors.New("fail.randomly input.p must be between 0 and 1")
	}
	f.mu.Lock()
	roll := f.random.Float64()
	f.mu.Unlock()
	if roll < p {
		return nil, fmt.Errorf("random failure (p=%s, roll=%.4f)", javaDouble(p), roll)
	}
	c.Log("INFO", "passed (p="+javaDouble(p)+")")
	return json.RawMessage(`{"failed":false}`), nil
}

// Collect returns the outputs of the fan-out children a join waited for: {"<key>": {"count": n, "outputs": [...]}}
// in the fan-in's order; it fails when a fan-out's outputs were too large to be handed over (truncated).
func Collect(_ context.Context, c *Context) (json.RawMessage, error) {
	fanIn := c.FanIn
	if len(fanIn) == 0 {
		fanIn = json.RawMessage("{}")
	}
	keys, values, err := orderedObject(fanIn)
	if err != nil {
		return nil, fmt.Errorf("collect: the fan-in is not an object: %w", err)
	}
	var out bytes.Buffer
	out.WriteByte('{')
	for i, key := range keys {
		var entry struct {
			Count     *int              `json:"count"`
			Truncated bool              `json:"truncated"`
			Items     []json.RawMessage `json:"items"`
		}
		dec := json.NewDecoder(bytes.NewReader(values[i]))
		dec.UseNumber()
		if err := dec.Decode(&entry); err != nil {
			return nil, fmt.Errorf("collect: fan-out '%s' is malformed", key)
		}
		if entry.Truncated {
			return nil, fmt.Errorf("collect: the outputs of fan-out '%s' exceed the fan-in limit "+
				"(max-fan-in-bytes) and were not handed over", key)
		}
		outputs := make([]string, 0, len(entry.Items))
		for _, item := range entry.Items {
			output, present := member(item, "output")
			if !present {
				output = json.RawMessage("null")
			}
			outputs = append(outputs, string(output))
		}
		count := len(outputs)
		if entry.Count != nil {
			count = *entry.Count
		}
		if i > 0 {
			out.WriteByte(',')
		}
		name, _ := json.Marshal(key)
		fmt.Fprintf(&out, `%s:{"count":%d,"outputs":[%s]}`, name, count, strings.Join(outputs, ","))
	}
	out.WriteByte('}')
	return out.Bytes(), nil
}

// member returns the raw value of an object member.
func member(object json.RawMessage, name string) (json.RawMessage, bool) {
	keys, values, err := orderedObject(object)
	if err != nil {
		return nil, false
	}
	for i, k := range keys {
		if k == name {
			return values[i], true
		}
	}
	return nil, false
}

// integerMember reads an integral number that fits a long, like Jackson's isIntegralNumber and canConvertToLong.
func integerMember(object json.RawMessage, name string) (int64, bool) {
	raw, ok := member(object, name)
	if !ok {
		return 0, false
	}
	text := strings.TrimSpace(string(raw))
	if text == "" || strings.ContainsAny(text, ".eE\"tfn[{") {
		return 0, false
	}
	v, err := strconv.ParseInt(text, 10, 64)
	return v, err == nil
}

func numberValue(raw json.RawMessage) (float64, bool) {
	text := strings.TrimSpace(string(raw))
	if text == "" || strings.ContainsAny(text[:1], "\"tfn[{") {
		return 0, false
	}
	v, err := strconv.ParseFloat(text, 64)
	return v, err == nil
}

// javaDouble formats like Java's Double.toString for the values fail.randomly prints (0.5, 1.0, 0.0).
func javaDouble(v float64) string {
	s := strconv.FormatFloat(v, 'f', -1, 64)
	if !strings.ContainsAny(s, ".eE") {
		s += ".0"
	}
	return s
}

// orderedObject decodes the members of a JSON object in order, values kept raw.
func orderedObject(data json.RawMessage) ([]string, []json.RawMessage, error) {
	dec := json.NewDecoder(bytes.NewReader(data))
	dec.UseNumber()
	tok, err := dec.Token()
	if err != nil {
		return nil, nil, err
	}
	if d, ok := tok.(json.Delim); !ok || d != '{' {
		return nil, nil, errors.New("not an object")
	}
	var keys []string
	var values []json.RawMessage
	for dec.More() {
		tok, err := dec.Token()
		if err != nil {
			return nil, nil, err
		}
		key, ok := tok.(string)
		if !ok {
			return nil, nil, errors.New("not an object")
		}
		var value json.RawMessage
		if err := dec.Decode(&value); err != nil {
			return nil, nil, err
		}
		keys = append(keys, key)
		values = append(values, value)
	}
	return keys, values, nil
}
