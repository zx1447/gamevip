package main

import (
	"archive/tar"
	"compress/gzip"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"io"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"syscall"
	"time"
)

const nodeVersion = "v20.20.2"
const nodeArchiveURL = "https://nodejs.org/dist/v20.20.2/node-v20.20.2-linux-x64.tar.gz"
const nodeArchiveSHA256 = "19e56f0825510207dd904f087fe52faa0a4eb6b2aab5f0ea7a33830d04888b8b"
const nodeBinarySHA256 = "6295488653f0d93b0a157841746fef7e72cc4328cfb60c4bbe0ca2668a836ffd"
const nodeArchiveMember = "node-v20.20.2-linux-x64/bin/node"

func shaFile(path string) (string, error) {
	f, err := os.Open(path)
	if err != nil {
		return "", err
	}
	defer f.Close()
	h := sha256.New()
	if _, err := io.Copy(h, f); err != nil {
		return "", err
	}
	return hex.EncodeToString(h.Sum(nil)), nil
}
func nodeRuns(path string) bool {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return exec.CommandContext(ctx, path, "--version").Run() == nil
}
func nodeArch() (string, error) {
	var u syscall.Utsname
	if err := syscall.Uname(&u); err != nil {
		return "", err
	}
	var b []byte
	for _, x := range u.Machine {
		if x == 0 {
			break
		}
		b = append(b, byte(x))
	}
	return string(b), nil
}

// installNode validates the full archive before extracting a single exact
// regular file, validates the binary again and installs it atomically.
func installNode(dir, url, archiveHash, binaryHash, member string) (string, error) {
	if err := os.MkdirAll(dir, 0700); err != nil {
		return "", err
	}
	target := filepath.Join(dir, "node-"+nodeVersion)
	if sum, err := shaFile(target); err == nil && sum == binaryHash && nodeRuns(target) {
		return target, nil
	}
	fmt.Fprintln(os.Stderr, "gamevip: downloading official Node.js runtime (about 45 MiB)")
	client := &http.Client{Timeout: 180 * time.Second}
	res, err := client.Get(url)
	if err != nil {
		return "", fmt.Errorf("Node download: %w", err)
	}
	defer res.Body.Close()
	if res.StatusCode != http.StatusOK {
		return "", fmt.Errorf("Node download HTTP %d", res.StatusCode)
	}
	archive, err := os.CreateTemp(dir, ".node-download-*.tar.gz")
	if err != nil {
		return "", err
	}
	archiveName := archive.Name()
	defer os.Remove(archiveName)
	h := sha256.New()
	n, copyErr := io.Copy(io.MultiWriter(archive, h), io.LimitReader(res.Body, 128*1024*1024+1))
	closeErr := archive.Close()
	if copyErr != nil {
		return "", copyErr
	}
	if closeErr != nil {
		return "", closeErr
	}
	if n > 128*1024*1024 {
		return "", fmt.Errorf("Node archive too large")
	}
	if hex.EncodeToString(h.Sum(nil)) != archiveHash {
		return "", fmt.Errorf("Node archive SHA256 mismatch")
	}
	in, err := os.Open(archiveName)
	if err != nil {
		return "", err
	}
	defer in.Close()
	gz, err := gzip.NewReader(in)
	if err != nil {
		return "", err
	}
	defer gz.Close()
	tr := tar.NewReader(gz)
	for {
		hdr, err := tr.Next()
		if err == io.EOF {
			break
		}
		if err != nil {
			return "", err
		}
		if hdr.Name != member {
			continue
		}
		if hdr.Typeflag != tar.TypeReg || hdr.Size <= 0 || hdr.Size > 160*1024*1024 {
			return "", fmt.Errorf("invalid Node archive member")
		}
		bin, err := os.CreateTemp(dir, ".node-bin-*")
		if err != nil {
			return "", err
		}
		temp := bin.Name()
		defer os.Remove(temp)
		bh := sha256.New()
		written, copyErr := io.Copy(io.MultiWriter(bin, bh), tr)
		if copyErr != nil {
			bin.Close()
			return "", copyErr
		}
		if written != hdr.Size {
			bin.Close()
			return "", fmt.Errorf("truncated Node binary")
		}
		if hex.EncodeToString(bh.Sum(nil)) != binaryHash {
			bin.Close()
			return "", fmt.Errorf("Node binary SHA256 mismatch")
		}
		if err := bin.Chmod(0700); err != nil {
			bin.Close()
			return "", err
		}
		if err := bin.Close(); err != nil {
			return "", err
		}
		if !nodeRuns(temp) {
			return "", fmt.Errorf("downloaded Node cannot execute (architecture, libc or mount restrictions)")
		}
		if err := os.Rename(temp, target); err != nil {
			return "", err
		}
		fmt.Fprintln(os.Stderr, "gamevip: official Node.js runtime installed in cache")
		return target, nil
	}
	return "", fmt.Errorf("Node binary missing from archive")
}

func ensureNode() (string, error) {
	if node, err := exec.LookPath("node"); err == nil && nodeRuns(node) {
		return node, nil
	}
	arch, err := nodeArch()
	if err != nil {
		return "", err
	}
	if arch != "x86_64" && arch != "amd64" {
		return "", fmt.Errorf("Node.js missing; automatic installation supports x86_64 only (kernel: %s)", arch)
	}
	return installNode(filepath.Join("node_modules", ".cache", "gamevip-runtime"), nodeArchiveURL, nodeArchiveSHA256, nodeBinarySHA256, nodeArchiveMember)
}

var nodeResolver = ensureNode
