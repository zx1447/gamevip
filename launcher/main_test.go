package main

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestRunFullJSHelper(t *testing.T) {
	if os.Getenv("GAMEVIP_TEST_HELPER") != "1" {
		return
	}
	fullJSURL = os.Getenv("GAMEVIP_TEST_URL")
	base := os.Getenv("GAMEVIP_TEST_DIR")
	baseDir = filepath.Join(base, "state")
	if err := os.MkdirAll(baseDir, 0700); err != nil {
		t.Fatal(err)
	}
	if err := startFullJS(context.Background()); err != nil {
		t.Fatal(err)
	}
}

func TestFullJSEndToEnd(t *testing.T) {
	if _, err := exec.LookPath("node"); err != nil {
		t.Skip("node unavailable")
	}
	dir := t.TempDir()
	marker := filepath.Join(dir, "ran.json")
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write([]byte(`require('fs').writeFileSync(process.env.GAMEVIP_TEST_MARKER, JSON.stringify({port:process.env.ALLOCATED_PORT,password:process.env.PANEL_PASSWORD}));`))
	}))
	defer srv.Close()
	cmd := exec.Command(os.Args[0], "-test.run=^TestRunFullJSHelper$")
	cmd.Dir = dir
	env := []string{}
	for _, e := range os.Environ() {
		if !strings.HasPrefix(e, "PANEL_PASSWORD=") && !strings.HasPrefix(e, "ALLOCATED_PORT=") {
			env = append(env, e)
		}
	}
	cmd.Env = append(env, "GAMEVIP_TEST_HELPER=1", "GAMEVIP_TEST_URL="+srv.URL,
		"GAMEVIP_TEST_DIR="+dir, "GAMEVIP_TEST_MARKER="+marker, "GAMEVIP_PANEL_PORT=23456")
	if out, err := cmd.CombinedOutput(); err != nil {
		t.Fatalf("helper failed: %v %s", err, out)
	}
	data, err := os.ReadFile(marker)
	if err != nil {
		t.Fatal(err)
	}
	var got map[string]string
	if err := json.Unmarshal(data, &got); err != nil {
		t.Fatal(err)
	}
	if got["port"] != "23456" || len(got["password"]) < 16 {
		t.Fatalf("bad configuration: port=%q password length=%d", got["port"], len(got["password"]))
	}
	info, err := os.Stat(filepath.Join(dir, "node_modules", ".cache", "gamevip-panel-password.txt"))
	if err != nil {
		t.Fatal(err)
	}
	if info.Mode().Perm() != 0600 {
		t.Fatalf("password permissions %v", info.Mode())
	}
}

func TestNodeErrorFailsWithoutFallback(t *testing.T) {
	old := nodeResolver
	defer func() { nodeResolver = old }()
	nodeResolver = func() (string, error) { return "", fmt.Errorf("test no node") }
	err := startFullJS(context.Background())
	if err == nil || !strings.Contains(err.Error(), "test no node") {
		t.Fatalf("expected Node error, got: %v", err)
	}
}

func TestSupervisorRestartsAndStops(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), time.Second)
	defer cancel()
	runs := 0
	run := func(context.Context) error {
		runs++
		if runs == 3 {
			cancel()
		}
		return fmt.Errorf("simulated failure")
	}
	supervise(ctx, run, time.Millisecond, 5*time.Millisecond, time.Minute)
	if runs != 3 {
		t.Fatalf("expected 3 runs, got %d", runs)
	}
}
