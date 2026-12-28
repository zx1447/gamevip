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

func TestFullJSPasswordPassthrough(t *testing.T) {
	if _, err := exec.LookPath("node"); err != nil {
		t.Skip("node unavailable")
	}
	for _, tc := range []struct {
		name string
		set  bool
	}{{"unset", false}, {"configured", true}} {
		t.Run(tc.name, func(t *testing.T) {
			dir := t.TempDir()
			marker := filepath.Join(dir, "ran.json")
			cache := filepath.Join(dir, "node_modules", ".cache")
			if err := os.MkdirAll(cache, 0700); err != nil {
				t.Fatal(err)
			}
			oldFile := filepath.Join(cache, "gamevip-panel-password.txt")
			if err := os.WriteFile(oldFile, []byte("old-file-do-not-touch\n"), 0600); err != nil {
				t.Fatal(err)
			}
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				_, _ = w.Write([]byte(`require('fs').writeFileSync(process.env.GAMEVIP_TEST_MARKER, JSON.stringify({port:process.env.ALLOCATED_PORT,hasPassword:Object.prototype.hasOwnProperty.call(process.env,'PANEL_PASSWORD'),password:process.env.PANEL_PASSWORD}));`))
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
			cmd.Env = append(env, "GAMEVIP_TEST_HELPER=1", "GAMEVIP_TEST_URL="+srv.URL, "GAMEVIP_TEST_DIR="+dir, "GAMEVIP_TEST_MARKER="+marker, "GAMEVIP_PANEL_PORT=23456")
			if tc.set {
				cmd.Env = append(cmd.Env, "PANEL_PASSWORD=test-panel-value")
			}
			if out, err := cmd.CombinedOutput(); err != nil {
				t.Fatalf("helper failed: %v %s", err, out)
			}
			data, err := os.ReadFile(marker)
			if err != nil {
				t.Fatal(err)
			}
			var got struct {
				Port        string `json:"port"`
				HasPassword bool   `json:"hasPassword"`
				Password    string `json:"password"`
			}
			if err := json.Unmarshal(data, &got); err != nil {
				t.Fatal(err)
			}
			if got.Port != "23456" || got.HasPassword != tc.set || (tc.set && got.Password != "test-panel-value") {
				t.Fatalf("environment not preserved: port=%s hasPassword=%v", got.Port, got.HasPassword)
			}
			old, err := os.ReadFile(oldFile)
			if err != nil || string(old) != "old-file-do-not-touch\n" {
				t.Fatal("existing password file changed")
			}
		})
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

func TestRunOnceDoesNotRestart(t *testing.T) {
	runs := 0
	run := func(context.Context) error { runs++; return fmt.Errorf("simulated failure") }
	runOnce(context.Background(), run)
	if runs != 1 {
		t.Fatalf("expected one run, got %d", runs)
	}
}
