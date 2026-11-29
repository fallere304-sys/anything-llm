// Package media holds the read-ahead cache for recordings and the shared live-stream hub.
package media

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
)

// Source opens a recording on the camera (full body, no Range).
type Source func(ctx context.Context, cam, name string) (*http.Response, error)

// Entry is one recording in the cache. It may still be downloading; readers follow the writer.
type Entry struct {
	key  string
	path string
	m    *Manager

	mu      sync.Mutex
	total   int64 // from Content-Length (-1 until the headers arrived)
	written int64
	done    bool
	err     error
	ready   chan struct{} // closed when total is known or the download failed
	rdone   bool          // ready was closed
	fin     chan struct{} // closed when the download ended (ok or not)
	last    time.Time
	refs    int
}

// Manager downloads recordings from the cameras once and serves them from disk.
type Manager struct {
	dir string
	src Source

	mu      sync.Mutex
	maxB    int64
	entries map[string]*Entry
	lanes   map[string]chan struct{} // per camera: one background download at a time
	active  map[string]int           // per camera: downloads in progress (any priority)
	fetches map[string]int           // per camera: how many times a recording was started from the camera
	bg      context.Context
	stop    context.CancelFunc
}

// NewManager prepares dir (stale partial files are removed, complete files are reused).
func NewManager(dir string, maxMB int, src Source) (*Manager, error) {
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return nil, err
	}
	bg, stop := context.WithCancel(context.Background())
	m := &Manager{dir: dir, src: src, maxB: int64(maxMB) << 20, entries: map[string]*Entry{},
		lanes: map[string]chan struct{}{}, active: map[string]int{}, fetches: map[string]int{}, bg: bg, stop: stop}
	ents, _ := os.ReadDir(dir)
	for _, de := range ents {
		p := filepath.Join(dir, de.Name())
		if strings.HasSuffix(de.Name(), ".part") {
			os.Remove(p)
			continue
		}
		if !strings.Contains(de.Name(), "__") || de.IsDir() {
			continue
		}
		if fi, err := de.Info(); err == nil {
			e := &Entry{key: de.Name(), path: p, m: m, total: fi.Size(), written: fi.Size(), done: true, rdone: true,
				ready: make(chan struct{}), fin: make(chan struct{}), last: fi.ModTime()}
			close(e.ready)
			close(e.fin)
			m.entries[e.key] = e
		}
	}
	return m, nil
}

// Close stops running downloads.
func (m *Manager) Close() { m.stop() }

// SetMax changes the size limit (MB).
func (m *Manager) SetMax(mb int) {
	m.mu.Lock()
	m.maxB = int64(mb) << 20
	m.mu.Unlock()
	m.evict("")
}

func key(cam, name string) string { return cam + "__" + name }

// Ensure starts (or joins) the download of cam/name. background=true downloads wait for the
// camera's single background lane; a recording somebody is watching (background=false) starts at once.
func (m *Manager) Ensure(cam, name string, background bool) *Entry {
	k := key(cam, name)
	m.mu.Lock()
	if e, ok := m.entries[k]; ok {
		e.mu.Lock()
		e.last = time.Now()
		e.mu.Unlock()
		m.mu.Unlock()
		return e
	}
	e := &Entry{key: k, path: filepath.Join(m.dir, k), m: m, total: -1,
		ready: make(chan struct{}), fin: make(chan struct{}), last: time.Now()}
	m.entries[k] = e
	m.fetches[cam]++
	m.active[cam]++
	lane := m.lanes[cam]
	if lane == nil {
		lane = make(chan struct{}, 1)
		m.lanes[cam] = lane
	}
	m.mu.Unlock()
	go m.download(e, cam, name, background, lane)
	return e
}

// Has reports whether cam/name is completely cached.
func (m *Manager) Has(cam, name string) bool {
	m.mu.Lock()
	e := m.entries[key(cam, name)]
	m.mu.Unlock()
	if e == nil {
		return false
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	return e.done && e.err == nil
}

// CameraFetches counts downloads started for cam (used by tests and the status screen).
func (m *Manager) CameraFetches(cam string) int {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.fetches[cam]
}

// Active is the number of downloads in progress for cam.
func (m *Manager) Active(cam string) int {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.active[cam]
}

// Remove drops cam/name from the cache (after the recording was deleted).
func (m *Manager) Remove(cam, name string) {
	k := key(cam, name)
	m.mu.Lock()
	e := m.entries[k]
	delete(m.entries, k)
	m.mu.Unlock()
	if e != nil {
		os.Remove(e.path)
		os.Remove(e.path + ".part")
	}
}

// Stats returns the number of complete entries and their bytes.
func (m *Manager) Stats() (n int, bytes int64) {
	m.mu.Lock()
	defer m.mu.Unlock()
	for _, e := range m.entries {
		e.mu.Lock()
		if e.done && e.err == nil {
			n++
			bytes += e.written
		}
		e.mu.Unlock()
	}
	return
}

func (m *Manager) download(e *Entry, cam, name string, background bool, lane chan struct{}) {
	finish := func(err error) {
		e.mu.Lock()
		e.err = err
		e.done = true
		if !e.rdone {
			e.rdone = true
			close(e.ready)
			e.total = 0
		}
		e.mu.Unlock()
		close(e.fin)
		m.mu.Lock()
		m.active[cam]--
		if err != nil {
			if m.entries[e.key] == e {
				delete(m.entries, e.key)
			}
		}
		m.mu.Unlock()
		if err != nil {
			os.Remove(e.path + ".part")
		} else {
			m.evict(e.key)
		}
	}
	if background {
		select {
		case lane <- struct{}{}:
			defer func() { <-lane }()
		case <-m.bg.Done():
			finish(m.bg.Err())
			return
		}
	}
	resp, err := m.src(m.bg, cam, name)
	if err != nil {
		finish(err)
		return
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		finish(fmt.Errorf("カメラの応答 %d", resp.StatusCode))
		return
	}
	f, err := os.OpenFile(e.path+".part", os.O_CREATE|os.O_TRUNC|os.O_WRONLY, 0o600)
	if err != nil {
		finish(err)
		return
	}
	e.mu.Lock()
	e.total = resp.ContentLength // -1 if the camera sent no length: then readers wait for the end
	e.rdone = true
	close(e.ready)
	e.mu.Unlock()
	buf := make([]byte, 256<<10)
	for {
		n, rerr := resp.Body.Read(buf)
		if n > 0 {
			if _, werr := f.Write(buf[:n]); werr != nil {
				f.Close()
				finish(werr)
				return
			}
			e.mu.Lock()
			e.written += int64(n)
			e.mu.Unlock()
		}
		if rerr == io.EOF {
			break
		}
		if rerr != nil {
			f.Close()
			finish(rerr)
			return
		}
	}
	if err := f.Close(); err != nil {
		finish(err)
		return
	}
	e.mu.Lock()
	short := e.total >= 0 && e.written != e.total
	if e.total < 0 {
		e.total = e.written
	}
	e.mu.Unlock()
	if short {
		finish(errors.New("カメラからの受信が途中で切れました"))
		return
	}
	// The reader opens the .part file by name; make the final name visible atomically.
	if err := os.Rename(e.path+".part", e.path); err != nil {
		finish(err)
		return
	}
	finish(nil)
}

// evict removes least recently used complete entries until the limit holds (keep is spared).
func (m *Manager) evict(keep string) {
	m.mu.Lock()
	defer m.mu.Unlock()
	var total int64
	type cand struct {
		e    *Entry
		last time.Time
	}
	var cs []cand
	for _, e := range m.entries {
		e.mu.Lock()
		if e.done && e.err == nil {
			total += e.written
			if e.key != keep && e.refs == 0 {
				cs = append(cs, cand{e, e.last})
			}
		}
		e.mu.Unlock()
	}
	sort.Slice(cs, func(i, j int) bool { return cs[i].last.Before(cs[j].last) })
	for _, c := range cs {
		if total <= m.maxB {
			break
		}
		total -= c.e.written
		delete(m.entries, c.e.key)
		os.Remove(c.e.path)
	}
}

// Wait blocks until the download ends and returns its error.
func (e *Entry) Wait(ctx context.Context) error {
	select {
	case <-e.fin:
	case <-ctx.Done():
		return ctx.Err()
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	return e.err
}

// Path is the file once the download is complete.
func (e *Entry) Path() string { return e.path }

func (e *Entry) hold() {
	e.m.mu.Lock()
	e.mu.Lock()
	e.refs++
	e.last = time.Now()
	e.mu.Unlock()
	e.m.mu.Unlock()
}
func (e *Entry) release() {
	e.mu.Lock()
	e.refs--
	e.mu.Unlock()
}

// Serve answers a (Range) request. A finished file goes through http.ServeContent; a file that is
// still arriving is followed by the reader, so playback starts before the download ends.
func (e *Entry) Serve(w http.ResponseWriter, r *http.Request) error {
	e.hold()
	defer e.release()
	select {
	case <-e.ready:
	case <-r.Context().Done():
		return r.Context().Err()
	}
	e.mu.Lock()
	err, done, total := e.err, e.done, e.total
	e.mu.Unlock()
	if err != nil {
		return err
	}
	if done {
		f, err := os.Open(e.path)
		if err != nil {
			return err
		}
		defer f.Close()
		fi, _ := f.Stat()
		w.Header().Set("Content-Type", sniff(f))
		w.Header().Set("Cache-Control", "private, max-age=3600")
		http.ServeContent(w, r, "", fi.ModTime(), f)
		return nil
	}
	if total < 0 {
		// no Content-Length from the camera: wait for the end, then serve the finished file
		if err := e.Wait(r.Context()); err != nil {
			return err
		}
		return e.Serve(w, r)
	}
	return e.serveGrowing(w, r, total)
}

func sniff(f *os.File) string {
	var b [512]byte
	n, _ := f.ReadAt(b[:], 0)
	return sniffBytes(b[:n])
}

func sniffBytes(b []byte) string {
	if len(b) >= 4 && b[0] == 0x1A && b[1] == 0x45 && b[2] == 0xDF && b[3] == 0xA3 {
		return "video/webm"
	}
	if len(b) >= 12 && string(b[4:8]) == "ftyp" {
		return "video/mp4"
	}
	return "application/octet-stream"
}

func parseRange(h string, total int64) (start, end int64, partial bool, ok bool) {
	if h == "" {
		return 0, total - 1, false, true
	}
	if !strings.HasPrefix(h, "bytes=") || strings.Contains(h, ",") {
		return 0, total - 1, false, true // ignore unsupported forms, send everything
	}
	spec := strings.TrimPrefix(h, "bytes=")
	a, b, found := strings.Cut(spec, "-")
	if !found {
		return 0, 0, false, false
	}
	if a == "" { // suffix
		n, err := strconv.ParseInt(b, 10, 64)
		if err != nil || n <= 0 {
			return 0, 0, false, false
		}
		if n > total {
			n = total
		}
		return total - n, total - 1, true, true
	}
	s, err := strconv.ParseInt(a, 10, 64)
	if err != nil || s >= total {
		return 0, 0, false, false
	}
	en := total - 1
	if b != "" {
		en, err = strconv.ParseInt(b, 10, 64)
		if err != nil || en < s {
			return 0, 0, false, false
		}
		if en > total-1 {
			en = total - 1
		}
	}
	return s, en, true, true
}

func (e *Entry) serveGrowing(w http.ResponseWriter, r *http.Request, total int64) error {
	start, end, partial, ok := parseRange(r.Header.Get("Range"), total)
	if !ok {
		w.Header().Set("Content-Range", fmt.Sprintf("bytes */%d", total))
		http.Error(w, "range not satisfiable", http.StatusRequestedRangeNotSatisfiable)
		return nil
	}
	f, err := os.Open(e.path + ".part")
	if err != nil { // renamed meanwhile: finished
		return e.Serve(w, r)
	}
	defer f.Close()
	wait := func(upto int64) error { // block until `upto` bytes have been written
		for {
			e.mu.Lock()
			wr, fin, ferr := e.written, e.done, e.err
			e.mu.Unlock()
			if wr >= upto {
				return nil
			}
			if fin {
				if ferr != nil {
					return ferr
				}
				return io.ErrUnexpectedEOF
			}
			select {
			case <-r.Context().Done():
				return r.Context().Err()
			case <-time.After(10 * time.Millisecond):
			}
		}
	}
	head := make([]byte, 512)
	n := int64(len(head))
	if n > total {
		n = total
	}
	if err := wait(n); err != nil {
		return err
	}
	rn, _ := f.ReadAt(head[:n], 0)
	h := w.Header()
	h.Set("Content-Type", sniffBytes(head[:rn]))
	h.Set("Accept-Ranges", "bytes")
	h.Set("Cache-Control", "no-store")
	h.Set("Content-Length", strconv.FormatInt(end-start+1, 10))
	if partial {
		h.Set("Content-Range", fmt.Sprintf("bytes %d-%d/%d", start, end, total))
		w.WriteHeader(http.StatusPartialContent)
	}
	buf := make([]byte, 128<<10)
	pos := start
	for pos <= end {
		want := pos + int64(len(buf))
		if want > end+1 {
			want = end + 1
		}
		if err := wait(pos + 1); err != nil {
			return abort(err)
		}
		e.mu.Lock()
		avail := e.written
		e.mu.Unlock()
		if avail < want {
			want = avail
		}
		rn, rerr := f.ReadAt(buf[:want-pos], pos)
		if rn > 0 {
			if _, werr := w.Write(buf[:rn]); werr != nil {
				return nil
			}
			pos += int64(rn)
		}
		if rerr != nil && rerr != io.EOF {
			return abort(rerr)
		}
	}
	return nil
}

// abort is returned for failures after the headers went out: the caller must cut the connection.
func abort(err error) error { return fmt.Errorf("%w: %v", http.ErrAbortHandler, err) }
