package media

import (
	"bytes"
	"context"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"strconv"
	"testing"
	"time"
)

// slowCamera sends data in chunks with a pause, like an old phone on Wi-Fi.
func slowCamera(t *testing.T, data []byte, failAt int) (*httptest.Server, *int) {
	hits := new(int)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		*hits++
		w.Header().Set("Content-Length", strconv.Itoa(len(data)))
		for i := 0; i < len(data); i += 20000 {
			if failAt > 0 && i >= failAt {
				panic(http.ErrAbortHandler)
			}
			w.Write(data[i:min(i+20000, len(data))])
			w.(http.Flusher).Flush()
			time.Sleep(10 * time.Millisecond)
		}
	}))
	t.Cleanup(srv.Close)
	return srv, hits
}

func newMgr(t *testing.T, srv *httptest.Server, maxMB int) *Manager {
	m, err := NewManager(t.TempDir(), maxMB, func(ctx context.Context, cam, name string) (*http.Response, error) {
		req, _ := http.NewRequestWithContext(ctx, "GET", srv.URL+"/rec/"+name, nil)
		return http.DefaultClient.Do(req)
	})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(m.Close)
	return m
}

func serve(e *Entry, rng string) (*httptest.ResponseRecorder, error) {
	w := httptest.NewRecorder()
	r := httptest.NewRequest("GET", "/x", nil)
	if rng != "" {
		r.Header.Set("Range", rng)
	}
	return w, e.Serve(w, r)
}

func TestFollowsDownloadAndRanges(t *testing.T) {
	data := bytes.Repeat([]byte("0123456789abcdef"), 25000) // 400 kB
	srv, hits := slowCamera(t, data, 0)
	m := newMgr(t, srv, 64)
	e := m.Ensure("c", "a.mp4", false)
	start := time.Now()
	w, err := serve(e, "bytes=390000-399999")
	if err != nil || w.Code != 206 || !bytes.Equal(w.Body.Bytes(), data[390000:]) {
		t.Fatalf("途中の Range: %v %d", err, w.Code)
	}
	if w.Header().Get("Content-Range") != "bytes 390000-399999/400000" {
		t.Fatalf("Content-Range: %s", w.Header().Get("Content-Range"))
	}
	_ = start
	w, _ = serve(e, "bytes=-100")
	if w.Code != 206 || !bytes.Equal(w.Body.Bytes(), data[len(data)-100:]) {
		t.Fatal("末尾の Range")
	}
	w, _ = serve(e, "bytes=999999-")
	if w.Code != 416 {
		t.Fatalf("範囲外: %d", w.Code)
	}
	if err := e.Wait(context.Background()); err != nil {
		t.Fatal(err)
	}
	w, _ = serve(e, "")
	if w.Code != 200 || !bytes.Equal(w.Body.Bytes(), data) {
		t.Fatal("全体")
	}
	if *hits != 1 || !m.Has("c", "a.mp4") {
		t.Fatalf("カメラへの取得 %d 回", *hits)
	}
}

func TestSecondRequestDuringDownloadJoins(t *testing.T) {
	data := bytes.Repeat([]byte("x"), 300000)
	srv, hits := slowCamera(t, data, 0)
	m := newMgr(t, srv, 64)
	a, b := m.Ensure("c", "a.mp4", false), m.Ensure("c", "a.mp4", true)
	if a != b {
		t.Fatal("同じ録画の二重取得")
	}
	a.Wait(context.Background())
	if *hits != 1 {
		t.Fatalf("取得 %d 回", *hits)
	}
}

func TestFailedDownloadAbortsReaderAndAllowsRetry(t *testing.T) {
	data := bytes.Repeat([]byte("y"), 200000)
	srv, _ := slowCamera(t, data, 100000)
	m := newMgr(t, srv, 64)
	e := m.Ensure("c", "a.mp4", false)
	if err := e.Wait(context.Background()); err == nil {
		t.Fatal("途中で切れたのに成功扱い")
	}
	if m.Has("c", "a.mp4") {
		t.Fatal("壊れたファイルがキャッシュに残った")
	}
	if ents, _ := os.ReadDir(m.dir); len(ents) != 0 {
		t.Fatalf("残骸: %v", ents)
	}
	if e2 := m.Ensure("c", "a.mp4", false); e2 == e {
		t.Fatal("失敗した取得を再利用した")
	}
}

func TestEvictsLeastRecentlyUsed(t *testing.T) {
	data := bytes.Repeat([]byte("z"), 600<<10)
	srv, _ := slowCamera(t, data, 0)
	m := newMgr(t, srv, 1) // 1 MB: room for one 600 kB file only
	m.maxB = 1000 << 10
	for _, n := range []string{"a.mp4", "b.mp4"} {
		m.Ensure("c", n, false).Wait(context.Background())
	}
	if m.Has("c", "a.mp4") || !m.Has("c", "b.mp4") {
		t.Fatal("古い方から消えるはず")
	}
	n, b := m.Stats()
	if n != 1 || b != int64(len(data)) {
		t.Fatalf("統計: %d %d", n, b)
	}
}

func TestReusesFilesAfterRestart(t *testing.T) {
	data := bytes.Repeat([]byte("q"), 50000)
	srv, hits := slowCamera(t, data, 0)
	m := newMgr(t, srv, 64)
	m.Ensure("c", "a.mp4", false).Wait(context.Background())
	os.WriteFile(m.dir+"/c__half.mp4.part", []byte("junk"), 0o600)
	m2, err := NewManager(m.dir, 64, m.src)
	if err != nil {
		t.Fatal(err)
	}
	defer m2.Close()
	if !m2.Has("c", "a.mp4") || *hits != 1 {
		t.Fatal("再起動でキャッシュを使えない")
	}
	if _, err := os.Stat(m.dir + "/c__half.mp4.part"); err == nil {
		t.Fatal("途中のファイルが残っている")
	}
	e := m2.Ensure("c", "a.mp4", false)
	w := httptest.NewRecorder()
	if err := e.Serve(w, httptest.NewRequest("GET", "/", nil)); err != nil {
		t.Fatal(err)
	}
	b, _ := io.ReadAll(w.Body)
	if len(b) != len(data) {
		t.Fatal("再起動後の配信")
	}
}
