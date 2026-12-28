package main

import (
	"context"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"time"
)

type memorySnapshot struct {
	events         string
	oom, oomKill   int64
	current, limit string
}

func eventCounter(s, key string) int64 {
	for _, line := range strings.Split(s, "\n") {
		f := strings.Fields(line)
		if len(f) == 2 && f[0] == key {
			n, err := strconv.ParseInt(f[1], 10, 64)
			if err == nil {
				return n
			}
		}
	}
	return -1
}
func readTrim(path string) string {
	b, e := os.ReadFile(path)
	if e != nil {
		return "unavailable"
	}
	return strings.TrimSpace(string(b))
}
func readMemorySnapshot() memorySnapshot {
	snap := memorySnapshot{oom: -1, oomKill: -1, current: "unavailable", limit: "unavailable"}
	dirs := []string{}
	if b, err := os.ReadFile("/proc/self/cgroup"); err == nil {
		for _, line := range strings.Split(string(b), "\n") {
			if strings.HasPrefix(line, "0::/") {
				rel := strings.TrimPrefix(strings.TrimPrefix(line, "0::"), "/")
				rel = filepath.Clean(rel)
				if rel != ".." && !strings.HasPrefix(rel, "../") {
					dirs = append(dirs, filepath.Join("/sys/fs/cgroup", rel))
				}
			}
		}
	}
	dirs = append(dirs, "/sys/fs/cgroup")
	for _, dir := range dirs {
		raw, err := os.ReadFile(filepath.Join(dir, "memory.events"))
		if err != nil {
			continue
		}
		snap.events = filepath.Join(dir, "memory.events")
		snap.oom = eventCounter(string(raw), "oom")
		snap.oomKill = eventCounter(string(raw), "oom_kill")
		snap.current = readTrim(filepath.Join(dir, "memory.current"))
		snap.limit = readTrim(filepath.Join(dir, "memory.max"))
		return snap
	}
	return snap
}
func delta(after, before int64) string {
	if after < 0 || before < 0 || after < before {
		return "unavailable"
	}
	return strconv.FormatInt(after-before, 10)
}

// Observe the actual Node child, without changing agent metric collection.
func runObserved(ctx context.Context, cmd *exec.Cmd, log io.Writer) error {
	before := readMemorySnapshot()
	started := time.Now()
	if err := cmd.Start(); err != nil {
		fmt.Fprintf(log, "[gamevip-diag] time=%s event=node_start_failed error=%q\n", time.Now().UTC().Format(time.RFC3339), err.Error())
		return err
	}
	fmt.Fprintf(log, "[gamevip-diag] time=%s event=node_start pid=%d cgroup_memory_current_bytes=%s cgroup_memory_max_bytes=%s\n", started.UTC().Format(time.RFC3339), cmd.Process.Pid, before.current, before.limit)
	err := cmd.Wait()
	after := readMemorySnapshot()
	status, code, sig, peak := "unknown", "unavailable", "none", "unavailable"
	if cmd.ProcessState != nil {
		if ws, ok := cmd.ProcessState.Sys().(syscall.WaitStatus); ok {
			switch {
			case ws.Signaled():
				status = "signaled"
				sig = ws.Signal().String()
			case ws.Exited():
				status = "exited"
				code = strconv.Itoa(ws.ExitStatus())
			}
		}
		if ru, ok := cmd.ProcessState.SysUsage().(*syscall.Rusage); ok {
			peak = strconv.FormatInt(int64(ru.Maxrss), 10)
		}
	}
	reason := "unknown"
	if ctx.Err() != nil {
		reason = "launcher_shutdown"
	} else if status == "signaled" && sig == syscall.SIGABRT.String() {
		reason = "SIGABRT_native_abort_check_node_stderr"
	} else if status == "signaled" && sig == syscall.SIGKILL.String() {
		reason = "SIGKILL_cause_unknown_check_oom_and_provider"
	} else if status == "exited" && code == "0" {
		reason = "normal_exit"
	} else if status == "exited" {
		reason = "nonzero_exit_check_node_stderr"
	}
	fmt.Fprintf(log, "[gamevip-diag] time=%s event=node_exit pid=%d lifetime_seconds=%.1f status=%s exit_code=%s signal=%q peak_rss_kib=%s cgroup_oom_delta=%s cgroup_oom_kill_delta=%s reason=%s\n", time.Now().UTC().Format(time.RFC3339), cmd.Process.Pid, time.Since(started).Seconds(), status, code, sig, peak, delta(after.oom, before.oom), delta(after.oomKill, before.oomKill), reason)
	if after.events == "" {
		fmt.Fprintln(log, "[gamevip-diag] cgroup memory events unavailable; OOM cannot be confirmed")
	}
	return err
}
