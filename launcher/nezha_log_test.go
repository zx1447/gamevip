package main

import (
	"bytes"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestNezhaTailNewAndTruncated(t *testing.T) {
	p := filepath.Join(t.TempDir(), "nzbg")
	if err := os.WriteFile(p, []byte("old\n"), 0600); err != nil {
		t.Fatal(err)
	}
	tail := newNezhaTail(p)
	var out bytes.Buffer
	tail.poll(&out)
	if out.Len() != 0 {
		t.Fatal("old data copied")
	}
	f, _ := os.OpenFile(p, os.O_APPEND|os.O_WRONLY, 0600)
	_, _ = f.WriteString("disconnected: test\n")
	_ = f.Close()
	tail.poll(&out)
	if !strings.Contains(out.String(), "disconnected: test") {
		t.Fatal("new data missing")
	}
	out.Reset()
	if err := os.WriteFile(p, []byte("new\n"), 0600); err != nil {
		t.Fatal(err)
	}
	tail.poll(&out)
	if out.String() != "new\n" {
		t.Fatalf("truncate: %q", out.String())
	}
}
func TestNezhaTailMissingAndCreated(t *testing.T) {
	p := filepath.Join(t.TempDir(), "nzbg")
	tail := newNezhaTail(p)
	var out bytes.Buffer
	tail.poll(&out)
	_ = os.WriteFile(p, []byte("online\n"), 0600)
	tail.poll(&out)
	if out.String() != "online\n" {
		t.Fatal("created file not read")
	}
}
