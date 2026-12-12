package handler

import (
	"context"
	"encoding/json"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"testing"
)

// The shared vectors under conformance/handlers (ADR 0012 test 20); the Java handlers run the same files.
type vectorFile struct {
	Handler string `json:"handler"`
	Cases   []struct {
		Name   string          `json:"name"`
		Input  json.RawMessage `json:"input"`
		FanIn  json.RawMessage `json:"fanIn"`
		Expect struct {
			Output      json.RawMessage `json:"output"`
			Error       *string         `json:"error"`
			ErrorPrefix *string         `json:"errorPrefix"`
			Logs        []string        `json:"logs"`
			OrderedKeys []string        `json:"orderedKeys"`
			Any         bool            `json:"any"`
		} `json:"expect"`
	} `json:"cases"`
}

func TestSharedHandlerVectors(t *testing.T) {
	files, err := filepath.Glob(filepath.Join("..", "..", "..", "conformance", "handlers", "*.json"))
	if err != nil || len(files) == 0 {
		t.Fatalf("no vectors found: %v", err)
	}
	seed := int64(7)
	registry := Builtins(&seed)
	for _, file := range files {
		data, err := os.ReadFile(file)
		if err != nil {
			t.Fatal(err)
		}
		var v vectorFile
		if err := json.Unmarshal(data, &v); err != nil {
			t.Fatalf("%s: %v", file, err)
		}
		h, ok := registry[v.Handler]
		if !ok {
			t.Fatalf("%s: no handler %s", file, v.Handler)
		}
		for _, c := range v.Cases {
			t.Run(v.Handler+"/"+c.Name, func(t *testing.T) {
				var logs []string
				ctx := &Context{TaskID: "t", RunID: "r", TaskKey: "k", Attempt: 1, Input: c.Input, FanIn: c.FanIn,
					Log: func(_, m string) { logs = append(logs, m) }}
				output, err := h(context.Background(), ctx)
				e := c.Expect
				if e.Any {
					return
				}
				switch {
				case e.Error != nil:
					if err == nil || err.Error() != *e.Error {
						t.Fatalf("error %v, want %q", err, *e.Error)
					}
					return
				case e.ErrorPrefix != nil:
					if err == nil || !strings.HasPrefix(err.Error(), *e.ErrorPrefix) {
						t.Fatalf("error %v, want prefix %q", err, *e.ErrorPrefix)
					}
					return
				}
				if err != nil {
					t.Fatalf("unexpected error %v", err)
				}
				if !sameJSON(output, e.Output) {
					t.Fatalf("output %s, want %s", output, e.Output)
				}
				for _, want := range e.Logs {
					found := false
					for _, got := range logs {
						found = found || got == want
					}
					if !found {
						t.Fatalf("log line %q missing in %v", want, logs)
					}
				}
				if len(e.OrderedKeys) > 0 {
					keys, _, _ := orderedObject(output)
					if !reflect.DeepEqual(keys, e.OrderedKeys) {
						t.Fatalf("keys %v, want %v", keys, e.OrderedKeys)
					}
				}
			})
		}
	}
}

// sameJSON compares two JSON values with numbers as doubles (the Java worker reads decimals as double).
func sameJSON(a, b json.RawMessage) bool {
	if len(a) == 0 {
		a = json.RawMessage("null")
	}
	if len(b) == 0 {
		b = json.RawMessage("null")
	}
	var x, y any
	if json.Unmarshal(a, &x) != nil || json.Unmarshal(b, &y) != nil {
		return false
	}
	return reflect.DeepEqual(x, y)
}

func TestSleepStopsWhenCancelled(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	_, err := Sleep(ctx, &Context{Input: json.RawMessage(`{"millis":60000}`), Log: func(string, string) {}})
	if err == nil {
		t.Fatal("a cancelled sleep must return an error")
	}
}
