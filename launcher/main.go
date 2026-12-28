// gamevip launcher: runs the selected full JavaScript CDN in Node.js.
// Failures are logged; no native or alternate monitor is started.
package main

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"fmt"
	"io"
	"net/http"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"strings"
	"syscall"
	"time"
)

var baseDir = "/tmp/.gamevip"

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

	// Never use the public CDN's default panel password. Keep a random one
	// in the server's file manager unless the operator provided one.
	cache := filepath.Join("node_modules", ".cache")
	if err := os.MkdirAll(cache, 0700); err != nil {
		return fmt.Errorf("cannot create panel cache: %w", err)
	}
	passwordFile := filepath.Join(cache, "gamevip-panel-password.txt")
	if os.Getenv("PANEL_PASSWORD") == "" {
		pass, err := os.ReadFile(passwordFile)
		if os.IsNotExist(err) {
			b := make([]byte, 24)
			if _, err := rand.Read(b); err != nil {
				return err
			}
			f, createErr := os.OpenFile(passwordFile, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
			if createErr != nil {
				return createErr
			}
			_, werr := f.WriteString(hex.EncodeToString(b) + "\n")
			cerr := f.Close()
			if werr != nil {
				return werr
			}
			if cerr != nil {
				return cerr
			}
			pass, err = os.ReadFile(passwordFile)
		}
		if err != nil {
			return err
		}
		password := strings.TrimSpace(string(pass))
		if len(password) < 16 {
			return fmt.Errorf("panel password file invalid; set PANEL_PASSWORD or fix file")
		}
		if err := os.Setenv("PANEL_PASSWORD", password); err != nil {
			return err
		}
	}
	if port := os.Getenv("GAMEVIP_PANEL_PORT"); port != "" {
		_ = os.Setenv("ALLOCATED_PORT", port)
	}
	fmt.Fprintln(os.Stderr, "gamevip: starting full JS CDN; panel password is configured via environment or node_modules/.cache/gamevip-panel-password.txt")
	cmd = exec.CommandContext(ctx, node, name)
	cmd.Stdout = os.Stdout
	cmd.Stderr = os.Stderr
	cmd.SysProcAttr = &syscall.SysProcAttr{Pdeathsig: syscall.SIGTERM}
	return runObserved(ctx, cmd, os.Stderr)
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
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGTERM, syscall.SIGINT)
	defer stop()
	supervise(ctx, startFullJS, 3*time.Second, 60*time.Second, 2*time.Minute)
}

// Restart only the same CDN after failure; backoff prevents tight crash loops.
func supervise(ctx context.Context, run func(context.Context) error, initial, max, stable time.Duration) {
	delay := initial
	for ctx.Err() == nil {
		started := time.Now()
		err := run(ctx)
		if ctx.Err() != nil {
			return
		}
		if time.Since(started) >= stable {
			delay = initial
		}
		fmt.Fprintf(os.Stderr, "gamevip: CDN exited (%v); restarting in %s\n", err, delay)
		timer := time.NewTimer(delay)
		select {
		case <-ctx.Done():
			if !timer.Stop() {
				<-timer.C
			}
			return
		case <-timer.C:
		}
		delay *= 2
		if delay > max {
			delay = max
		}
	}
}
