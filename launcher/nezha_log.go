package main

import (
	"fmt"
	"io"
	"os"
	"time"
)

// Copy only new nzbg bytes. The existing file is intentionally not replayed.
// The CDN owns this file and can truncate or replace it at any time.
type nezhaTail struct {
	path   string
	offset int64
	file   os.FileInfo
}

func newNezhaTail(path string) *nezhaTail {
	t := &nezhaTail{path: path}
	if info, err := os.Stat(path); err == nil {
		t.file = info
		t.offset = info.Size()
	}
	return t
}
func (t *nezhaTail) poll(dst io.Writer) {
	f, err := os.Open(t.path)
	if err != nil {
		return
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil || !info.Mode().IsRegular() {
		return
	}
	if t.file != nil && (!os.SameFile(t.file, info) || info.Size() < t.offset) {
		t.offset = 0
	}
	t.file = info
	if _, err = f.Seek(t.offset, io.SeekStart); err != nil {
		return
	}
	n, err := io.Copy(dst, io.LimitReader(f, 1024*1024))
	t.offset += n
	if err != nil {
		fmt.Fprintf(os.Stderr, "gamevip: diagnostic log write failed: %v\n", err)
	}
}
func followNezhaLog(path string, dst io.Writer) func() {
	t := newNezhaTail(path)
	done := make(chan struct{})
	finished := make(chan struct{})
	go func() {
		defer close(finished)
		ticker := time.NewTicker(time.Second)
		defer ticker.Stop()
		for {
			select {
			case <-ticker.C:
				t.poll(dst)
			case <-done:
				t.poll(dst)
				return
			}
		}
	}()
	return func() { close(done); <-finished }
}
