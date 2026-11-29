package server

import (
	"bytes"
	"encoding/json"
	"fmt"
	"image/color"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"z4viewer/internal/config"
	"z4viewer/internal/mockcam"
)

var (
	mp4Once sync.Once
	mp4Data []byte
)

// testMP4 returns a real H.264 MP4 of about 2 s (ffmpeg), or skips the test.
func testMP4(t *testing.T) []byte {
	t.Helper()
	mp4Once.Do(func() {
		if _, err := exec.LookPath("ffmpeg"); err != nil {
			return
		}
		p := filepath.Join(os.TempDir(), fmt.Sprintf("z4v-test-%d.mp4", os.Getpid()))
		defer os.Remove(p)
		cmd := exec.Command("ffmpeg", "-y", "-loglevel", "error", "-f", "lavfi", "-i", "testsrc=size=160x120:rate=10",
			"-t", "2", "-c:v", "libx264", "-pix_fmt", "yuv420p", "-movflags", "+faststart", p)
		if cmd.Run() == nil {
			mp4Data, _ = os.ReadFile(p)
		}
	})
	if mp4Data == nil {
		t.Skip("ffmpeg がないためスキップ")
	}
	return mp4Data
}

type env struct {
	t     *testing.T
	dir   string
	cams  []*mockcam.Camera
	srvs  []*httptest.Server
	cfg   *config.Holder
	s     *Server
	h     http.Handler
	ids   []string
	motel string
}

type envOpt struct {
	cams    int
	archive bool
	keep    int
	maxGB   float64
	extPw   string
	lanPw   bool
}

// jst formats a time as a camera file name.
func recName(t time.Time, n int) string {
	jst := t.In(time.FixedZone("j", 9*3600))
	if n > 0 {
		return jst.Format("20060102_150405") + fmt.Sprintf("_%d.mp4", n)
	}
	return jst.Format("20060102_150405") + ".mp4"
}

func newEnv(t *testing.T, o envOpt) *env {
	t.Helper()
	if o.cams == 0 {
		o.cams = 1
	}
	dir := t.TempDir()
	e := &env{t: t, dir: dir}
	cfg := config.Default(dir)
	cfg.PollSeconds = 1
	cfg.CameraUTCOffset = 540
	for i := 0; i < o.cams; i++ {
		cam := mockcam.New(color.RGBA{uint8(40 * (i + 1)), 90, 160, 255})
		srv := httptest.NewServer(cam.Handler())
		t.Cleanup(srv.Close)
		e.cams, e.srvs = append(e.cams, cam), append(e.srvs, srv)
		id := fmt.Sprintf("cam%d", i+1)
		e.ids = append(e.ids, id)
		cfg.Cameras = append(cfg.Cameras, config.Camera{ID: id, Name: "カメラ" + id, Host: strings.TrimPrefix(srv.URL, "http://")})
	}
	cfg.Archive.Enabled = o.archive
	if o.keep > 0 {
		cfg.Archive.KeepDays = o.keep
	}
	if o.maxGB > 0 {
		cfg.Archive.MaxGB = o.maxGB
	}
	if o.extPw != "" {
		if err := cfg.SetPassword(o.extPw); err != nil {
			t.Fatal(err)
		}
	}
	cfg.LANPassword = o.lanPw
	b, _ := json.Marshal(cfg)
	path := filepath.Join(dir, "config.json")
	os.WriteFile(path, b, 0o600)
	e.start(path)
	return e
}

func (e *env) start(path string) {
	h, err := config.Load(path, e.dir)
	if err != nil {
		e.t.Fatal(err)
	}
	s, err := New(h, e.dir, func(string, ...any) {})
	if err != nil {
		e.t.Fatal(err)
	}
	s.Start()
	e.cfg, e.s, e.h = h, s, s.Handler(false)
	e.t.Cleanup(s.Close)
}

func (e *env) restart() {
	e.s.Close()
	e.start(filepath.Join(e.dir, "config.json"))
}

func (e *env) do(method, path, remote string, hdr map[string]string, body any) *httptest.ResponseRecorder {
	return e.doWith(e.h, method, path, remote, hdr, body)
}

func (e *env) doWith(h http.Handler, method, path, remote string, hdr map[string]string, body any) *httptest.ResponseRecorder {
	var rd *bytes.Reader
	if body != nil {
		b, _ := json.Marshal(body)
		rd = bytes.NewReader(b)
	} else {
		rd = bytes.NewReader(nil)
	}
	r := httptest.NewRequest(method, path, rd)
	if remote == "" {
		remote = "192.168.10.50:5555"
	}
	r.RemoteAddr = remote
	r.Host = "192.168.10.2:8765"
	if h, ok := hdr["Host"]; ok {
		r.Host = h
	}
	for k, v := range hdr {
		r.Header.Set(k, v)
	}
	w := httptest.NewRecorder()
	h.ServeHTTP(w, r)
	return w
}

var act = map[string]string{"X-Z4-Action": "1"}

func (e *env) getJSON(path string, v any) {
	e.t.Helper()
	w := e.do("GET", path, "", nil, nil)
	if w.Code != 200 {
		e.t.Fatalf("GET %s: %d %s", path, w.Code, w.Body.String())
	}
	if err := json.Unmarshal(w.Body.Bytes(), v); err != nil {
		e.t.Fatal(err)
	}
}

func waitFor(t *testing.T, what string, d time.Duration, f func() bool) {
	t.Helper()
	end := time.Now().Add(d)
	for time.Now().Before(end) {
		if f() {
			return
		}
		time.Sleep(25 * time.Millisecond)
	}
	t.Fatalf("時間内に満たされませんでした: %s", what)
}

type tlResp struct {
	Cams map[string][][]any `json:"cams"`
}

func (e *env) timeline(cams ...string) map[string][][]any {
	var r tlResp
	now := time.Now().UnixMilli()
	q := fmt.Sprintf("/api/timeline?from=%d&to=%d", now-30*86400000, now+3600000)
	if len(cams) > 0 {
		q += "&cams=" + strings.Join(cams, ",")
	}
	e.getJSON(q, &r)
	return r.Cams
}

func (e *env) waitCount(cam string, n int) {
	e.t.Helper()
	waitFor(e.t, fmt.Sprintf("%s の索引が %d 件", cam, n), 5*time.Second, func() bool { return len(e.timeline(cam)[cam]) == n })
}
