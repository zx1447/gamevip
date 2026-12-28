package main

import (
	"bytes"
	"context"
	"os/exec"
	"strings"
	"testing"
)

func TestEventCounter(t *testing.T) {
	if n := eventCounter("low 0\noom 3\noom_kill 2\n", "oom_kill"); n != 2 {
		t.Fatal(n)
	}
	if n := eventCounter("oom 3\n", "oom_kill"); n != -1 {
		t.Fatal(n)
	}
}
func TestObservedNonzero(t *testing.T) {
	var log bytes.Buffer
	cmd := exec.Command("/bin/sh", "-c", "exit 42")
	if err := runObserved(context.Background(), cmd, &log); err == nil {
		t.Fatal("expected nonzero")
	}
	s := log.String()
	for _, term := range []string{"event=node_start", "event=node_exit", "exit_code=42", "reason=nonzero_exit_check_node_stderr"} {
		if !strings.Contains(s, term) {
			t.Fatalf("missing %q: %s", term, s)
		}
	}
}
func TestObservedSignal(t *testing.T) {
	var log bytes.Buffer
	cmd := exec.Command("/bin/sh", "-c", "kill -TERM $$")
	if err := runObserved(context.Background(), cmd, &log); err == nil {
		t.Fatal("expected signal")
	}
	s := log.String()
	for _, term := range []string{"status=signaled", "signal=\"terminated\"", "reason=unknown"} {
		if !strings.Contains(s, term) {
			t.Fatalf("missing %q: %s", term, s)
		}
	}
}
