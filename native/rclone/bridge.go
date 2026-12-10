// SPDX-License-Identifier: Apache-2.0

// Package main connects ReFra to the unmodified rclone PikPak backend.
package main

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"path"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/rclone/rclone/backend/local"
	"github.com/rclone/rclone/backend/pikpak"
	"github.com/rclone/rclone/backend/pikpak/api"
	"github.com/rclone/rclone/fs"
	"github.com/rclone/rclone/fs/config/configmap"
	"github.com/rclone/rclone/fs/config/configstruct"
	"github.com/rclone/rclone/fs/config/obscure"
	"golang.org/x/oauth2"
)

type accountConfig struct {
	mu     sync.RWMutex
	values configmap.Simple
}

func (c *accountConfig) Get(key string) (string, bool) {
	c.mu.RLock()
	defer c.mu.RUnlock()
	return c.values.Get(key)
}

func (c *accountConfig) Set(key, value string) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.values.Set(key, value)
}

type session struct {
	remote  fs.Fs
	ctx     context.Context
	close   context.CancelFunc
	config  *accountConfig
	options pikpak.Options
}

type reader struct {
	stream   io.ReadCloser
	cancel   context.CancelFunc
	mu       sync.Mutex
	terminal error
}

type request struct {
	Op, User, Password, Path, Source, Token, DeviceID string
	Session, Reader, Offset                           int64
	Names                                             []string
}

type entry struct {
	Path      string `json:"path"`
	Directory bool   `json:"directory"`
	Size      int64  `json:"size"`
	Modified  int64  `json:"modified"`
}

type response struct {
	Data    any    `json:"data,omitempty"`
	Error   string `json:"error,omitempty"`
	Missing bool   `json:"missing,omitempty"`
}

var (
	nextID   atomic.Int64
	sessions sync.Map
	readers  sync.Map
)

func openSession(req request) (map[string]any, error) {
	if req.User == "" || req.Password == "" {
		return nil, errors.New("PikPak account and password are required")
	}
	obscured, err := obscure.Obscure(req.Password)
	if err != nil {
		return nil, err
	}
	reg, err := fs.Find("pikpak")
	if err != nil {
		return nil, err
	}
	settings := &accountConfig{values: configmap.Simple{
		"user": req.User, "pass": obscured, "token": req.Token,
		"device_id": req.DeviceID, "use_trash": "true",
	}}
	mapping := fs.ConfigMap(reg.Prefix, reg.Options, "", nil).ClearSetters().AddGetter(settings, configmap.PriorityNormal)
	mapping.AddSetter(settings)
	var options pikpak.Options
	if err := configstruct.Set(mapping, &options); err != nil {
		return nil, err
	}
	ctx, ci := fs.AddConfig(context.Background())
	ci.ConnectTimeout = fs.Duration(20 * time.Second)
	ci.Timeout = fs.Duration(60 * time.Second)
	ctx, stop := context.WithCancel(ctx)
	auth, cancel := context.WithTimeout(ctx, 90*time.Second)
	defer cancel()
	if req.Token == "" {
		if _, err = reg.Config(auth, "refra-pikpak", mapping, fs.ConfigIn{State: "authorize"}); err != nil {
			stop()
			return nil, err
		}
	}
	remote, err := pikpak.NewFs(ctx, "refra-pikpak", "", mapping)
	if err == nil {
		_, err = remote.(fs.UserInfoer).UserInfo(auth)
	}
	if err != nil {
		stop()
		return nil, err
	}
	id := nextID.Add(1)
	sessions.Store(id, &session{remote: remote, ctx: ctx, close: stop, config: settings, options: options})
	return map[string]any{"id": id}, nil
}

func validPath(value string) bool {
	return value == "" || (!strings.HasPrefix(value, "/") && value == path.Clean(value) &&
		value != "." && value != ".." && !strings.HasPrefix(value, "../") && !strings.ContainsRune(value, 0))
}

// For GCID verification ReFra reads PikPak metadata with the same authorized
// session that rclone uses for transfers. The proof is kept in memory only.
func (s *session) metadataAuth(ctx context.Context, refresh bool) (map[string]string, error) {
	read := func() (map[string]string, bool) {
		tokenJSON, _ := s.config.Get("token")
		proofJSON, _ := s.config.Get("captcha_token")
		device, _ := s.config.Get("device_id")
		var token oauth2.Token
		var proof api.CaptchaToken
		if json.Unmarshal([]byte(tokenJSON), &token) != nil || !token.Valid() ||
			json.Unmarshal([]byte(proofJSON), &proof) != nil || !proof.Valid() || device == "" {
			return nil, false
		}
		return map[string]string{
			"accessToken":  token.AccessToken,
			"captchaToken": proof.CaptchaToken,
			"deviceId":     device,
			"userAgent":    s.options.UserAgent,
		}, true
	}
	if refresh {
		// A rejected directory request is retried through the stock backend,
		// which owns refreshing authorization for this exact endpoint.
		if _, err := s.remote.List(ctx, ""); err != nil {
			return nil, err
		}
	} else if auth, ok := read(); ok {
		return auth, nil
	} else if _, err := s.remote.(fs.UserInfoer).UserInfo(ctx); err != nil {
		return nil, err
	}
	if auth, ok := read(); ok {
		return auth, nil
	}
	return nil, errors.New("PikPak metadata authorization is unavailable")
}

func (s *session) run(req request) (any, error) {
	if !validPath(req.Path) {
		return nil, errors.New("Invalid PikPak path")
	}
	if req.Op == "standardNames" {
		names := make([]string, len(req.Names))
		for i, name := range req.Names {
			names[i] = s.options.Enc.ToStandardName(name)
		}
		return names, nil
	}
	if req.Op == "credentials" {
		token, _ := s.config.Get("token")
		device, _ := s.config.Get("device_id")
		return map[string]string{"token": token, "deviceId": device}, nil
	}
	if req.Op == "openReader" {
		return s.openReader(req.Path, req.Offset)
	}
	timeout := 2 * time.Minute
	if req.Op == "write" {
		timeout = 12 * time.Hour
	}
	ctx, done := context.WithTimeout(s.ctx, timeout)
	defer done()
	switch req.Op {
	case "list":
		listed, err := s.remote.List(ctx, req.Path)
		if err != nil {
			return nil, err
		}
		result := make([]entry, 0, len(listed))
		for _, item := range listed {
			_, directory := item.(fs.Directory)
			modified := item.ModTime(ctx)
			var millis int64
			if !modified.IsZero() {
				millis = modified.UnixMilli()
			}
			result = append(result, entry{item.Remote(), directory, item.Size(), millis})
		}
		return result, nil
	case "stat":
		obj, err := s.remote.NewObject(ctx, req.Path)
		if err != nil {
			return nil, err
		}
		return obj.Size(), nil
	case "mkdir":
		return nil, s.remote.Mkdir(ctx, req.Path)
	case "remove":
		obj, err := s.remote.NewObject(ctx, req.Path)
		if err != nil {
			return nil, err
		}
		return nil, obj.Remove(ctx)
	case "write":
		// ReFra backs up files. Never intentionally update an existing object.
		if _, err := s.remote.NewObject(ctx, req.Path); err == nil {
			return nil, errors.New("PikPak target already exists")
		} else if !errors.Is(err, fs.ErrorObjectNotFound) {
			return nil, err
		}
		source, err := openLocalObject(ctx, req.Source)
		if err != nil {
			return nil, err
		}
		stream, err := source.Open(ctx)
		if err != nil {
			return nil, err
		}
		defer stream.Close()
		_, err = s.remote.Put(ctx, stream, fs.NewOverrideRemote(source, req.Path))
		return nil, err
	case "metadataAuth":
		return s.metadataAuth(ctx, false)
	case "refreshMetadataAuth":
		return s.metadataAuth(ctx, true)
	case "storage":
		return s.remote.Features().About(ctx)
	default:
		return nil, errors.New("Unknown PikPak operation")
	}
}

func openLocalObject(ctx context.Context, filename string) (fs.Object, error) {
	reg, err := fs.Find("local")
	if err != nil {
		return nil, err
	}
	mapping := fs.ConfigMap(reg.Prefix, reg.Options, "", configmap.Simple{"copy_links": "true"})
	directory, err := local.NewFs(ctx, "refra-media", filepath.Dir(filename), mapping)
	if err != nil {
		return nil, err
	}
	return directory.NewObject(ctx, filepath.Base(filename))
}

func (s *session) openReader(remotePath string, offset int64) (int64, error) {
	if offset < 0 {
		return 0, errors.New("Invalid PikPak read offset")
	}
	ctx, cancel := context.WithCancel(s.ctx)
	obj, err := s.remote.NewObject(ctx, remotePath)
	if err != nil {
		cancel()
		return 0, err
	}
	stream, err := obj.Open(ctx, &fs.SeekOption{Offset: offset})
	if err != nil {
		cancel()
		return 0, err
	}
	id := nextID.Add(1)
	readers.Store(id, &reader{stream: stream, cancel: cancel})
	return id, nil
}

func dispatch(req request) (any, error) {
	switch req.Op {
	case "connect":
		return openSession(req)
	case "close":
		if stored, ok := sessions.LoadAndDelete(req.Session); ok {
			stored.(*session).close()
		}
		return nil, nil
	case "closeReader":
		if stored, ok := readers.LoadAndDelete(req.Reader); ok {
			r := stored.(*reader)
			r.cancel()
			return nil, r.stream.Close()
		}
		return nil, nil
	}
	stored, ok := sessions.Load(req.Session)
	if !ok {
		return nil, errors.New("PikPak connection is closed")
	}
	return stored.(*session).run(req)
}

func handleRequest(input []byte) []byte {
	var req request
	err := json.Unmarshal(input, &req)
	var data any
	if err == nil {
		data, err = dispatch(req)
	}
	result := response{Data: data}
	if err != nil {
		result.Error = err.Error()
		result.Missing = errors.Is(err, fs.ErrorObjectNotFound) || errors.Is(err, fs.ErrorDirNotFound)
	}
	output, err := json.Marshal(result)
	if err != nil {
		return []byte(`{"error":"Cannot encode PikPak response"}`)
	}
	return output
}

func readStream(id int64, dst []byte) int {
	stored, ok := readers.Load(id)
	if !ok {
		return -2
	}
	r := stored.(*reader)
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.terminal == nil {
		n, err := r.stream.Read(dst)
		r.terminal = err
		if n > 0 || err == nil {
			return n
		}
	}
	if errors.Is(r.terminal, io.EOF) {
		return -1
	}
	return -2
}

func main() {}
