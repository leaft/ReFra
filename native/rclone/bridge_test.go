// SPDX-License-Identifier: Apache-2.0

package main

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/rclone/rclone/fs"
	"github.com/rclone/rclone/fs/config/configmap"
)

type existingTarget struct {
	fs.Fs
}

func (existingTarget) NewObject(context.Context, string) (fs.Object, error) {
	return nil, nil
}

func (existingTarget) Put(context.Context, io.Reader, fs.ObjectInfo, ...fs.OpenOption) (fs.Object, error) {
	panic("must not overwrite a pre-existing PikPak target")
}

func TestWriteRefusesExistingTarget(t *testing.T) {
	s := session{ctx: context.Background(), remote: existingTarget{}}
	_, err := s.run(request{Op: "write", Path: "Camera/photo.jpg"})
	if err == nil || err.Error() != "PikPak target already exists" {
		t.Fatalf("expected conflict, got %v", err)
	}
}

func TestRejectTraversalAndClosedSessions(t *testing.T) {
	s := session{ctx: context.Background()}
	if _, err := s.run(request{Op: "remove", Path: "Camera/../photo.jpg"}); err == nil {
		t.Fatal("bridge accepted a noncanonical path")
	}
	var result response
	if err := json.Unmarshal(handleRequest([]byte(`{"op":"stat","session":-1,"path":"a.jpg"}`)), &result); err != nil {
		t.Fatal(err)
	}
	if result.Error != "PikPak connection is closed" || result.Missing {
		t.Fatalf("unexpected bridge result: %+v", result)
	}
}

type truncatedReader struct {
	io.Reader
}

func (truncatedReader) Read(p []byte) (int, error) {
	return copy(p, "abc"), io.ErrUnexpectedEOF
}

func (truncatedReader) Close() error { return nil }

func TestTruncatedStreamReportsErrorAfterLastBytes(t *testing.T) {
	id := nextID.Add(1)
	readers.Store(id, &reader{stream: truncatedReader{}})
	t.Cleanup(func() { readers.Delete(id) })
	buffer := make([]byte, 1024)
	if n := readStream(id, buffer); n != 3 || string(buffer[:n]) != "abc" {
		t.Fatal("stream discarded bytes received before truncation")
	}
	if n := readStream(id, buffer); n != -2 {
		t.Fatalf("truncation did not surface as a read error: %d", n)
	}
}

func TestLocalRcloneSourceCanBeReopenedAndRanged(t *testing.T) {
	dir := t.TempDir()
	file := filepath.Join(dir, "original.jpg")
	if err := os.WriteFile(file, []byte("original-bytes"), 0600); err != nil {
		t.Fatal(err)
	}
	source, err := openLocalObject(context.Background(), file)
	if err != nil {
		t.Fatal(err)
	}
	if dst := fs.NewOverrideRemote(source, "Camera/测试.jpg"); dst.Remote() != "Camera/测试.jpg" || dst.UnWrap() != source {
		t.Fatal("the destination should preserve the local seekable source")
	}
	stream, err := source.Open(context.Background(), &fs.RangeOption{Start: 9, End: 13})
	if err != nil {
		t.Fatal(err)
	}
	defer stream.Close()
	got, err := io.ReadAll(stream)
	if err != nil && !errors.Is(err, io.EOF) {
		t.Fatal(err)
	}
	if !strings.EqualFold(string(got), "bytes") {
		t.Fatalf("incorrect range data: %q", got)
	}
}

type refreshedSession struct {
	fs.Fs
	config    *accountConfig
	refreshes int
}

func (f *refreshedSession) UserInfo(context.Context) (map[string]string, error) {
	f.refreshes++
	f.config.Set("token", `{"access_token":"new-access"}`)
	f.config.Set("captcha_token", `{"captcha_token":"new-proof"}`)
	return nil, nil
}

func TestMetadataAuthorizationRefreshesThroughRclone(t *testing.T) {
	config := &accountConfig{values: configmap.Simple{
		"token": `{"access_token":"old-access"}`,
		"captcha_token": `{"captcha_token":"old-proof","expiry":"` +
			time.Now().Add(-time.Minute).UTC().Format(time.RFC3339) + `"}`,
		"device_id": "registered-device",
	}}
	remote := &refreshedSession{config: config}
	s := session{ctx: context.Background(), remote: remote, config: config}
	for range 2 {
		data, err := s.run(request{Op: "metadataAuth"})
		if err != nil {
			t.Fatal(err)
		}
		auth := data.(map[string]string)
		if auth["accessToken"] != "new-access" || auth["captchaToken"] != "new-proof" ||
			auth["deviceId"] != "registered-device" {
			t.Fatal("metadata did not receive the current rclone session")
		}
	}
	if remote.refreshes != 1 {
		t.Fatalf("rclone session refreshed %d times, expected once", remote.refreshes)
	}
}
