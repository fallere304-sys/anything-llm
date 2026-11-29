package media

import (
	"context"
	"errors"
	"fmt"
	"io"
	"mime"
	"mime/multipart"
	"net/http"
	"strings"
	"sync"
	"time"
)

// MaxViewers is how many browsers may watch one camera at once. The camera itself is asked for a
// single stream, whatever the number of viewers.
const MaxViewers = 6

// Hub fans one upstream MJPEG stream out to many viewers. The upstream is opened when the first
// viewer arrives, kept open (and reopened after failures) while anybody watches, and closed when the
// last viewer leaves, so the camera only makes JPEGs while somebody looks.
type Hub struct {
	open func(ctx context.Context) (*http.Response, error)

	mu        sync.Mutex
	subs      map[*sub]struct{}
	cancel    context.CancelFunc
	connected bool
	lastFrame []byte
	lastAt    time.Time
	lastErr   string
	opens     int
}

type sub struct{ ch chan []byte }

// NewHub creates a hub; open starts one upstream connection.
func NewHub(open func(ctx context.Context) (*http.Response, error)) *Hub {
	return &Hub{open: open, subs: map[*sub]struct{}{}}
}

// Info reports the state for the status screen.
func (h *Hub) Info() (viewers int, connected bool, lastFrame time.Time, lastErr string) {
	h.mu.Lock()
	defer h.mu.Unlock()
	return len(h.subs), h.connected, h.lastAt, h.lastErr
}

// Opens counts upstream connections made so far (tests).
func (h *Hub) Opens() int {
	h.mu.Lock()
	defer h.mu.Unlock()
	return h.opens
}

// ErrTooMany is returned when MaxViewers is reached.
var ErrTooMany = errors.New("同時に見られる数の上限です")

func (h *Hub) join() (*sub, error) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if len(h.subs) >= MaxViewers {
		return nil, ErrTooMany
	}
	s := &sub{ch: make(chan []byte, 1)}
	h.subs[s] = struct{}{}
	if h.cancel == nil {
		ctx, cancel := context.WithCancel(context.Background())
		h.cancel = cancel
		go h.run(ctx)
	}
	if h.lastFrame != nil && time.Since(h.lastAt) < 2*time.Second {
		s.ch <- h.lastFrame
	}
	return s, nil
}

func (h *Hub) leave(s *sub) {
	h.mu.Lock()
	defer h.mu.Unlock()
	delete(h.subs, s)
	if len(h.subs) == 0 && h.cancel != nil {
		h.cancel() // propagate the disconnect to the camera
		h.cancel = nil
		h.connected = false
	}
}

func (h *Hub) broadcast(frame []byte) {
	h.mu.Lock()
	defer h.mu.Unlock()
	h.lastFrame, h.lastAt = frame, time.Now()
	for s := range h.subs {
		select { // latest frame wins: a slow viewer never slows the others or the camera
		case <-s.ch:
		default:
		}
		s.ch <- frame
	}
}

func (h *Hub) run(ctx context.Context) {
	backoff := time.Second
	for ctx.Err() == nil {
		start := time.Now()
		err := h.once(ctx)
		h.mu.Lock()
		h.connected = false
		if err != nil && ctx.Err() == nil {
			h.lastErr = err.Error()
		}
		h.mu.Unlock()
		if ctx.Err() != nil {
			return
		}
		if time.Since(start) > 10*time.Second {
			backoff = time.Second
		}
		select {
		case <-ctx.Done():
			return
		case <-time.After(backoff):
		}
		if backoff < 10*time.Second {
			backoff *= 2
		}
	}
}

func (h *Hub) once(ctx context.Context) error {
	h.mu.Lock()
	h.opens++
	h.mu.Unlock()
	cctx, cancel := context.WithCancel(ctx)
	defer cancel()
	resp, err := h.open(cctx)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		return fmt.Errorf("カメラの応答 %d", resp.StatusCode)
	}
	mt, params, err := mime.ParseMediaType(resp.Header.Get("Content-Type"))
	if err != nil || !strings.HasPrefix(mt, "multipart/") || params["boundary"] == "" {
		return errors.New("カメラの映像の形式が想定と違います")
	}
	// Watchdog: a stream that stops delivering frames is cut and reopened.
	wd := time.AfterFunc(10*time.Second, cancel)
	defer wd.Stop()
	mr := multipart.NewReader(resp.Body, strings.TrimPrefix(params["boundary"], "--"))
	for {
		part, err := mr.NextRawPart()
		if err != nil {
			return err
		}
		b, err := io.ReadAll(io.LimitReader(part, 8<<20))
		if err != nil {
			return err
		}
		wd.Reset(10 * time.Second)
		if len(b) < 4 {
			continue
		}
		h.mu.Lock()
		h.connected = true
		h.lastErr = ""
		h.mu.Unlock()
		h.broadcast(b)
	}
}

// Serve streams frames to one viewer until the viewer goes away.
func (h *Hub) Serve(w http.ResponseWriter, r *http.Request) error {
	s, err := h.join()
	if err != nil {
		return err
	}
	defer h.leave(s)
	w.Header().Set("Content-Type", "multipart/x-mixed-replace; boundary=frame")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(200)
	fl, _ := w.(http.Flusher)
	if fl != nil {
		fl.Flush()
	}
	rc := http.NewResponseController(w)
	for {
		select {
		case <-r.Context().Done():
			return nil
		case f := <-s.ch:
			_ = rc.SetWriteDeadline(time.Now().Add(10 * time.Second))
			if _, err := fmt.Fprintf(w, "--frame\r\nContent-Type: image/jpeg\r\nContent-Length: %d\r\n\r\n", len(f)); err != nil {
				return nil
			}
			if _, err := w.Write(f); err != nil {
				return nil
			}
			if _, err := io.WriteString(w, "\r\n"); err != nil {
				return nil
			}
			if fl != nil {
				fl.Flush()
			}
		}
	}
}
