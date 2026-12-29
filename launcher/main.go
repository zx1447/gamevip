// gamevip launcher: runs the selected full JavaScript CDN in Node.js.
// Failures are logged; no native or alternate monitor is started.
package main

import (
	"context"
	"fmt"
	"io"
	"net/http"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"syscall"
	"time"
)

var baseDir = "/tmp/.gamevip"
var diagOutput io.Writer = os.Stderr

func fetch(url string, limit int64) ([]byte, error) {
	client := &http.Client{Timeout: 30 * time.Second}
	req, err := http.NewRequest("GET", url, nil)
	if err != nil {
		return nil, err
	}
	req.Header.Set("User-Agent", "Mozilla/5.0")
	req.Header.Set("Cache-Control", "no-cache")
	resp, err := client.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		return nil, fmt.Errorf("http %d", resp.StatusCode)
	}
	return io.ReadAll(io.LimitReader(resp.Body, limit))
}

var fullJSURL = "https://cdnnzdailijs.pages.dev/cdnnzdailijs.js"

// startFullJS runs the user-selected full JS CDN, not merely its config.
// Preparation errors are logged; no alternate agent is started.
func startFullJS(ctx context.Context) error {
	node, err := nodeResolver()
	if err != nil {
		return fmt.Errorf("Node.js unavailable: %w", err)
	}
	data, err := fetch(fullJSURL, 512*1024)
	if err != nil {
		return fmt.Errorf("CDN download failed: %w", err)
	}
	if len(data) == 0 {
		return fmt.Errorf("CDN returned empty script")
	}
	name := filepath.Join(baseDir, "full-cdn.js")
	tmp := filepath.Join(baseDir, "full-cdn.tmp.js")
	if err := os.WriteFile(tmp, data, 0600); err != nil {
		return err
	}
	defer os.Remove(tmp)
	cmd := exec.CommandContext(ctx, node, "--check", tmp)
	if err := cmd.Run(); err != nil {
		return fmt.Errorf("CDN script syntax check failed: %w", err)
	}
	if err := os.Rename(tmp, name); err != nil {
		return err
	}

	// Leave PANEL_PASSWORD entirely unchanged: the CDN owns its password policy.
	if port := os.Getenv("GAMEVIP_PANEL_PORT"); port != "" {
		_ = os.Setenv("ALLOCATED_PORT", port)
	}
	fmt.Fprintln(diagOutput, "gamevip: starting full JS CDN; password settings are controlled by the CDN")
	cmd = exec.CommandContext(ctx, node, name)
	cmd.Stdout = diagOutput
	cmd.Stderr = diagOutput
	cmd.SysProcAttr = &syscall.SysProcAttr{Pdeathsig: syscall.SIGTERM}
	return runObserved(ctx, cmd, diagOutput)
}

func main() {
	if err := os.MkdirAll(baseDir, 0700); err != nil {
		return
	}
	// Single instance: a second Load (server restart in same container)
	// must not spawn a duplicate agent.
	lock, err := os.OpenFile(filepath.Join(baseDir, "lock"), os.O_CREATE|os.O_RDWR, 0600)
	if err != nil {
		return
	}
	if err := syscall.Flock(int(lock.Fd()), syscall.LOCK_EX|syscall.LOCK_NB); err != nil {
		return
	}
	defer lock.Close()

	// The supervising process retains the lock for its entire lifetime.
	if err := os.MkdirAll(filepath.Join("node_modules", ".cache"), 0700); err == nil {
		if log, err := os.OpenFile(filepath.Join("node_modules", ".cache", "gamevip-launcher.log"), os.O_CREATE|os.O_WRONLY|os.O_APPEND, 0600); err == nil {
			_ = syscall.Dup2(int(log.Fd()), 1)
			_ = syscall.Dup2(int(log.Fd()), 2)
		}
	}
	root := os.Getenv("GAMEVIP_DIAG_DIR")
	if root == "" {
		root = "."
	}
	report, reportErr := os.OpenFile(filepath.Join(root, "nezha-diagnostic.log"), os.O_CREATE|os.O_WRONLY|os.O_APPEND, 0600)
	if reportErr != nil {
		fmt.Fprintf(os.Stderr, "gamevip: cannot open root diagnostic log: %v\n", reportErr)
	} else {
		defer report.Close()
		diagOutput = io.MultiWriter(os.Stderr, report)
		fmt.Fprintf(diagOutput, "\n[gamevip-diag] time=%s event=launcher_start; times are UTC; may contain sensitive information\n", time.Now().UTC().Format(time.RFC3339))
	}
	stopTail := followNezhaLog(filepath.Join("node_modules", ".cache", "nzbg"), diagOutput)
	defer stopTail()
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGTERM, syscall.SIGINT)
	defer stop()
	runOnce(ctx, startFullJS)
}

// Run the CDN once. Log the outcome without restarting or using a fallback.
func runOnce(ctx context.Context, run func(context.Context) error) {
	err := run(ctx)
	if ctx.Err() != nil {
		fmt.Fprintln(diagOutput, "gamevip: launcher stopped; CDN will not be restarted")
		return
	}
	if err != nil {
		fmt.Fprintf(diagOutput, "gamevip: CDN exited (%v); automatic restart disabled\n", err)
	} else {
		fmt.Fprintln(diagOutput, "gamevip: CDN exited normally; automatic restart disabled")
	}
}
