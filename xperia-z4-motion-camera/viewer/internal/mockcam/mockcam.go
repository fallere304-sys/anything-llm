// Package mockcam is a stand-in for a Z4 MotionCam used by the tests and the browser checks. It
// implements the camera API that the viewer uses.
package mockcam

import (
	"bytes"
	"encoding/json"
	"fmt"
	"image"
	"image/color"
	"image/jpeg"
	"io"
	"net/http"
	"sort"
	"strings"
	"sync"
	"time"
)

// Rec is a stored recording.
type Rec struct {
	Name string
	Data []byte
	Dur  int64 // ms; -1 = unknown
	Mod  time.Time
}

// Camera is the mock.
type Camera struct {
	Color color.RGBA

	mu         sync.Mutex
	recs       map[string]*Rec
	state      string
	monitoring bool
	rotation   int
	down       bool
	hits       map[string]int
	streams    int
	maxStreams int
	rangeReqs  int
	ctype      string
	pin        string // when set, /api/monitoring needs pin=... (a kiosk camera)
	pinFails   int
	pinLocked  time.Time
	pinTries   int
}

// New returns a camera whose stream is drawn in color c.
func New(c color.RGBA) *Camera {
	return &Camera{Color: c, recs: map[string]*Rec{}, state: "watching", monitoring: true,
		hits: map[string]int{}, maxStreams: 3, ctype: "video/mp4"}
}

// SetContentType makes /rec answer with another type (WebM for Chromium in the browser checks).
func (c *Camera) SetContentType(t string) { c.mu.Lock(); c.ctype = t; c.mu.Unlock() }

// SetPin makes monitoring switches need this PIN, like a camera whose kiosk is on: 401 pin_required /
// pin_wrong, and 429 pin_locked for 15 minutes after 5 wrong tries.
func (c *Camera) SetPin(pin string) {
	c.mu.Lock()
	c.pin = pin
	c.pinFails = 0
	c.pinLocked = time.Time{}
	c.mu.Unlock()
}

// PinTries counts the PIN checks that reached the camera (not the locked ones).
func (c *Camera) PinTries() int { c.mu.Lock(); defer c.mu.Unlock(); return c.pinTries }

// Add stores a recording.
func (c *Camera) Add(name string, data []byte, durMs int64) {
	c.mu.Lock()
	c.recs[name] = &Rec{Name: name, Data: data, Dur: durMs, Mod: time.Now()}
	c.mu.Unlock()
}

// Remove deletes a recording the way the camera's own cleanup would.
func (c *Camera) Remove(name string) { c.mu.Lock(); delete(c.recs, name); c.mu.Unlock() }

// Names lists the stored names.
func (c *Camera) Names() []string {
	c.mu.Lock()
	defer c.mu.Unlock()
	var n []string
	for k := range c.recs {
		n = append(n, k)
	}
	sort.Strings(n)
	return n
}

// SetState sets the "state" field of /api/status.
func (c *Camera) SetState(s string) { c.mu.Lock(); c.state = s; c.mu.Unlock() }

// Monitoring returns the current monitoring flag.
func (c *Camera) Monitoring() bool { c.mu.Lock(); defer c.mu.Unlock(); return c.monitoring }

// SetDown simulates an outage: connections are dropped and running streams end.
func (c *Camera) SetDown(d bool) { c.mu.Lock(); c.down = d; c.mu.Unlock() }

// Hits returns how many requests started with prefix (e.g. "/rec/x.mp4").
func (c *Camera) Hits(prefix string) int {
	c.mu.Lock()
	defer c.mu.Unlock()
	n := 0
	for k, v := range c.hits {
		if strings.HasPrefix(k, prefix) {
			n += v
		}
	}
	return n
}

// OpenStreams is the number of /stream.mjpg connections now open.
func (c *Camera) OpenStreams() int { c.mu.Lock(); defer c.mu.Unlock(); return c.streams }

func (c *Camera) isDown() bool { c.mu.Lock(); defer c.mu.Unlock(); return c.down }

// Handler returns the camera's HTTP API.
func (c *Camera) Handler() http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if c.isDown() {
			if hj, ok := w.(http.Hijacker); ok {
				if conn, _, err := hj.Hijack(); err == nil {
					conn.Close()
					return
				}
			}
			http.Error(w, "down", 503)
			return
		}
		c.mu.Lock()
		c.hits[r.URL.Path]++
		c.mu.Unlock()
		p := r.URL.Path
		switch {
		case r.Method == "GET" && p == "/api/status":
			c.mu.Lock()
			st := map[string]any{"state": c.state, "battery": 87, "tempC": 31.5, "monitoring": c.monitoring,
				"rotation": c.rotation, "mode": "motion", "policy": map[string]any{"active": true}, "futureField": 1}
			c.mu.Unlock()
			writeJSON(w, st)
		case r.Method == "GET" && p == "/api/recordings":
			c.mu.Lock()
			list := make([]map[string]any, 0, len(c.recs))
			for _, rc := range c.recs {
				list = append(list, map[string]any{"name": rc.Name, "size": len(rc.Data), "duration": rc.Dur, "modified": rc.Mod.UnixMilli()})
			}
			c.mu.Unlock()
			sort.Slice(list, func(i, j int) bool { return list[i]["name"].(string) > list[j]["name"].(string) })
			writeJSON(w, list)
		case r.Method == "GET" && strings.HasPrefix(p, "/rec/"):
			c.serveRec(w, r, strings.TrimPrefix(p, "/rec/"))
		case r.Method == "GET" && strings.HasPrefix(p, "/thumb/"):
			c.mu.Lock()
			_, ok := c.recs[strings.TrimPrefix(p, "/thumb/")]
			c.mu.Unlock()
			if !ok {
				http.NotFound(w, r)
				return
			}
			w.Header().Set("Content-Type", "image/jpeg")
			w.Write(c.frame(0))
		case r.Method == "GET" && p == "/snapshot.jpg":
			w.Header().Set("Content-Type", "image/jpeg")
			w.Write(c.frame(0))
		case r.Method == "GET" && p == "/stream.mjpg":
			c.serveStream(w, r)
		case r.Method == "POST" && p == "/api/delete":
			if r.Header.Get("X-Z4-Action") != "delete" {
				http.Error(w, "forbidden", 403)
				return
			}
			body, _ := io.ReadAll(io.LimitReader(r.Body, 1<<20))
			res := map[string][]string{"deleted": {}, "failed": {}}
			for _, n := range strings.Split(strings.TrimSpace(string(body)), "\n") {
				if n == "" {
					continue
				}
				c.mu.Lock()
				_, ok := c.recs[n]
				delete(c.recs, n)
				c.mu.Unlock()
				if ok {
					res["deleted"] = append(res["deleted"], n)
				} else {
					res["failed"] = append(res["failed"], n)
				}
			}
			writeJSON(w, res)
		case r.Method == "POST" && p == "/api/monitoring":
			if r.Header.Get("X-Z4-Action") != "monitoring" {
				http.Error(w, "forbidden", 403)
				return
			}
			r.ParseForm()
			c.mu.Lock()
			if c.pin != "" {
				given := r.Form.Get("pin")
				fail := func(code string, status int) {
					c.mu.Unlock()
					w.Header().Set("Content-Type", "application/json; charset=utf-8")
					w.WriteHeader(status)
					fmt.Fprintf(w, `{"ok":false,"error":"%s"}`, code)
				}
				switch {
				case time.Now().Before(c.pinLocked):
					fail("pin_locked", 429)
					return
				case given == "":
					fail("pin_required", 401)
					return
				case given != c.pin:
					c.pinTries++
					if c.pinFails++; c.pinFails >= 5 {
						c.pinLocked = time.Now().Add(15 * time.Minute)
						fail("pin_locked", 429)
						return
					}
					fail("pin_wrong", 401)
					return
				}
				c.pinTries++
				c.pinFails = 0
			}
			c.monitoring = r.Form.Get("on") == "true"
			m := c.monitoring
			c.mu.Unlock()
			writeJSON(w, map[string]any{"ok": true, "monitoring": m})
		default:
			http.NotFound(w, r)
		}
	})
}

func writeJSON(w http.ResponseWriter, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	_ = json.NewEncoder(w).Encode(v)
}

func (c *Camera) serveRec(w http.ResponseWriter, r *http.Request, name string) {
	c.mu.Lock()
	rc := c.recs[name]
	ct := c.ctype
	if r.Header.Get("Range") != "" {
		c.rangeReqs++
	}
	c.mu.Unlock()
	if rc == nil {
		http.NotFound(w, r)
		return
	}
	w.Header().Set("Content-Type", ct)
	http.ServeContent(w, r, name, rc.Mod, bytes.NewReader(rc.Data))
}

// RangeRequests is the number of /rec requests that carried a Range header.
func (c *Camera) RangeRequests() int { c.mu.Lock(); defer c.mu.Unlock(); return c.rangeReqs }

func (c *Camera) frame(n int) []byte {
	img := image.NewRGBA(image.Rect(0, 0, 320, 240))
	for y := 0; y < 240; y++ {
		for x := 0; x < 320; x++ {
			img.Set(x, y, c.Color)
		}
	}
	bx := (n * 7) % 280
	for y := 100; y < 140; y++ {
		for x := bx; x < bx+40; x++ {
			img.Set(x, y, color.RGBA{255, 255, 255, 255})
		}
	}
	var b bytes.Buffer
	_ = jpeg.Encode(&b, img, &jpeg.Options{Quality: 60})
	return b.Bytes()
}

func (c *Camera) serveStream(w http.ResponseWriter, r *http.Request) {
	c.mu.Lock()
	if c.streams >= c.maxStreams {
		c.mu.Unlock()
		http.Error(w, "too many streams", 503)
		return
	}
	c.streams++
	c.mu.Unlock()
	defer func() { c.mu.Lock(); c.streams--; c.mu.Unlock() }()
	w.Header().Set("Content-Type", "multipart/x-mixed-replace; boundary=frame")
	w.WriteHeader(200)
	fl, _ := w.(http.Flusher)
	for n := 0; ; n++ {
		if c.isDown() {
			return
		}
		f := c.frame(n)
		if _, err := fmt.Fprintf(w, "--frame\r\nContent-Type: image/jpeg\r\nContent-Length: %d\r\n\r\n", len(f)); err != nil {
			return
		}
		if _, err := w.Write(f); err != nil {
			return
		}
		io.WriteString(w, "\r\n")
		if fl != nil {
			fl.Flush()
		}
		select {
		case <-r.Context().Done():
			return
		case <-time.After(66 * time.Millisecond):
		}
	}
}
