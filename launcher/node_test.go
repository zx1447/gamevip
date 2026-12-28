package main

import (
	"archive/tar"
	"bytes"
	"compress/gzip"
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
)

func hashBytes(b []byte) string { s := sha256.Sum256(b); return hex.EncodeToString(s[:]) }
func mockArchive(t *testing.T, member string, bin []byte) []byte {
	t.Helper()
	var out bytes.Buffer
	gz := gzip.NewWriter(&out)
	tarw := tar.NewWriter(gz)
	if err := tarw.WriteHeader(&tar.Header{Name: member, Mode: 0700, Size: int64(len(bin)), Typeflag: tar.TypeReg}); err != nil {
		t.Fatal(err)
	}
	if _, err := tarw.Write(bin); err != nil {
		t.Fatal(err)
	}
	if err := tarw.Close(); err != nil {
		t.Fatal(err)
	}
	if err := gz.Close(); err != nil {
		t.Fatal(err)
	}
	return out.Bytes()
}
func TestInstallNodeVerifyAndCache(t *testing.T) {
	bin := []byte("#!/bin/sh\necho mock-node\n")
	archive := mockArchive(t, nodeArchiveMember, bin)
	requests := 0
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { requests++; _, _ = w.Write(archive) }))
	defer srv.Close()
	dir := t.TempDir()
	dest, err := installNode(dir, srv.URL, hashBytes(archive), hashBytes(bin), nodeArchiveMember)
	if err != nil {
		t.Fatal(err)
	}
	if requests != 1 {
		t.Fatalf("unexpected requests %d", requests)
	}
	st, err := os.Stat(dest)
	if err != nil {
		t.Fatal(err)
	}
	if st.Mode().Perm() != 0700 {
		t.Fatalf("bad mode %v", st.Mode())
	}
	if _, err := installNode(dir, srv.URL, hashBytes(archive), hashBytes(bin), nodeArchiveMember); err != nil {
		t.Fatal(err)
	}
	if requests != 1 {
		t.Fatalf("cache was not used, requests %d", requests)
	}
	if err := os.WriteFile(dest, []byte("corrupted"), 0700); err != nil {
		t.Fatal(err)
	}
	if _, err := installNode(dir, srv.URL, hashBytes(archive), hashBytes(bin), nodeArchiveMember); err != nil {
		t.Fatal(err)
	}
	if requests != 2 {
		t.Fatalf("corrupt cache did not trigger download: %d", requests)
	}
}
func TestInstallNodeRejectsBadHash(t *testing.T) {
	bin := []byte("#!/bin/sh\nexit 0\n")
	archive := mockArchive(t, nodeArchiveMember, bin)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { _, _ = w.Write(archive) }))
	defer srv.Close()
	dir := t.TempDir()
	if _, err := installNode(dir, srv.URL, fmt.Sprintf("%064d", 0), hashBytes(bin), nodeArchiveMember); err == nil {
		t.Fatal("accepted wrong hash")
	}
	if _, err := os.Stat(filepath.Join(dir, "node-"+nodeVersion)); !os.IsNotExist(err) {
		t.Fatalf("unexpected installed file: %v", err)
	}
}
func TestOfficialNodeArchiveWhenProvided(t *testing.T) {
	archivePath := os.Getenv("GAMEVIP_TEST_OFFICIAL_ARCHIVE")
	if archivePath == "" {
		t.Skip("local official archive not provided")
	}
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { http.ServeFile(w, r, archivePath) }))
	defer srv.Close()
	dest, err := installNode(t.TempDir(), srv.URL, nodeArchiveSHA256, nodeBinarySHA256, nodeArchiveMember)
	if err != nil {
		t.Fatal(err)
	}
	if !nodeRuns(dest) {
		t.Fatal("official Node binary is not runnable")
	}
}
