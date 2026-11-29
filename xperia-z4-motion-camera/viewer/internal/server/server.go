// Package server is the viewer: it keeps an index of every camera's recordings, relays video with a
// read-ahead cache, optionally archives recordings on this computer, and serves the web screen.
package server

import (
	"context"
	"crypto/tls"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"z4viewer/internal/camera"
	"z4viewer/internal/cert"
	"z4viewer/internal/config"
	"z4viewer/internal/media"
	"z4viewer/internal/store"
	"z4viewer/internal/web"
)

// camState is the live state of one configured camera.
type camState struct {
	cam    config.Camera
	client *camera.Client
	hub    *media.Hub
	cancel context.CancelFunc
	kick   chan struct{}
	arch   atomic.Bool // archive worker running

	mu       sync.Mutex
	conn     string // "unknown" | "ok" | "down"
	fails    int
	lastOK   time.Time
	lastErr  string
	status   map[string]any
	recsAt   time.Time
	lastSt   string
	recCount int
}

// Server ties everything together.
type Server struct {
	cfg  *config.Holder
	dir  string
	st   *store.Store
	mgr  *media.Manager
	lim  *limiter
	logf func(string, ...any)

	ctx    context.Context
	stop   context.CancelFunc
	mu     sync.RWMutex
	cams   map[string]*camState
	order  []string
	certM  *cert.Manager
	retMu  sync.Mutex
	bulkMu sync.Mutex
}

// New builds a server from the configuration; call Start to begin polling.
func New(cfg *config.Holder, dataDir string, logf func(string, ...any)) (*Server, error) {
	if logf == nil {
		logf = log.Printf
	}
	if err := os.MkdirAll(dataDir, 0o700); err != nil {
		return nil, err
	}
	st, err := store.Open(filepath.Join(dataDir, "index.db"))
	if err != nil {
		return nil, fmt.Errorf("索引を開けません: %w", err)
	}
	c := cfg.Get()
	s := &Server{cfg: cfg, dir: dataDir, st: st, lim: newLimiter(), logf: logf, cams: map[string]*camState{}}
	s.mgr, err = media.NewManager(c.Cache.Dir, c.Cache.MaxMB, func(ctx context.Context, cam, name string) (*http.Response, error) {
		cs := s.cam(cam)
		if cs == nil {
			return nil, errors.New("unknown camera")
		}
		return cs.client.Rec(ctx, name, "")
	})
	if err != nil {
		return nil, err
	}
	s.ctx, s.stop = context.WithCancel(context.Background())
	return s, nil
}

// Start begins polling the cameras and the archive/retention work.
func (s *Server) Start() {
	s.applyConfig()
	s.reconcileArchive()
	go s.housekeeping()
}

// Close stops background work.
func (s *Server) Close() {
	s.stop()
	s.mgr.Close()
	s.st.Close()
}

func (s *Server) cam(id string) *camState {
	s.mu.RLock()
	defer s.mu.RUnlock()
	return s.cams[id]
}

func (s *Server) camList() []*camState {
	s.mu.RLock()
	defer s.mu.RUnlock()
	out := make([]*camState, 0, len(s.order))
	for _, id := range s.order {
		out = append(out, s.cams[id])
	}
	return out
}

// applyConfig (re)creates the per-camera workers after a configuration change.
func (s *Server) applyConfig() {
	cfg := s.cfg.Get()
	s.mu.Lock()
	next := map[string]*camState{}
	var order []string
	for _, c := range cfg.Cameras {
		order = append(order, c.ID)
		if old := s.cams[c.ID]; old != nil && old.cam.Host == c.Host {
			old.mu.Lock()
			old.cam = c
			old.mu.Unlock()
			next[c.ID] = old
			continue
		}
		cs := &camState{cam: c, client: camera.New(c.Host), conn: "unknown", kick: make(chan struct{}, 1)}
		cl := cs.client
		cs.hub = media.NewHub(func(ctx context.Context) (*http.Response, error) { return cl.Stream(ctx) })
		ctx, cancel := context.WithCancel(s.ctx)
		cs.cancel = cancel
		next[c.ID] = cs
		go s.pollLoop(ctx, cs)
	}
	for id, old := range s.cams {
		if next[id] != old && old.cancel != nil {
			old.cancel()
		}
	}
	s.cams, s.order = next, order
	s.mu.Unlock()
	s.mgr.SetMax(cfg.Cache.MaxMB)
	_ = s.st.PruneCameras(order)
}

// ---- HTTP plumbing ----

func writeJSON(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}

func httpErr(w http.ResponseWriter, code int, msg string) {
	writeJSON(w, code, map[string]any{"error": msg})
}

func readJSON(w http.ResponseWriter, r *http.Request, v any) bool {
	r.Body = http.MaxBytesReader(w, r.Body, 1<<20)
	if err := json.NewDecoder(r.Body).Decode(v); err != nil {
		httpErr(w, 400, "リクエストを読めません")
		return false
	}
	return true
}

// Handler returns the HTTP handler. viaTLS says which listener it serves.
func (s *Server) Handler(viaTLS bool) http.Handler {
	mux := http.NewServeMux()
	api := func(pattern string, h http.HandlerFunc, o apiOpts) {
		mux.HandleFunc(pattern, s.guard(viaTLS, o, h))
	}
	mux.Handle("GET /", web.Handler())
	api("POST /api/login", s.handleLogin(viaTLS), apiOpts{public: true, post: true})
	api("POST /api/logout", s.handleLogout, apiOpts{public: true, post: true})
	api("GET /api/state", s.handleState, apiOpts{})
	api("GET /api/timeline", s.handleTimeline, apiOpts{})
	api("GET /api/cam/{id}/rec/{name}", s.handleRec, apiOpts{})
	api("GET /api/cam/{id}/thumb/{name}", s.handleThumb, apiOpts{})
	api("GET /api/cam/{id}/live", s.handleLive, apiOpts{})
	api("GET /api/cam/{id}/snapshot", s.handleSnapshot, apiOpts{})
	api("POST /api/cam/{id}/monitoring", s.handleMonitoring, apiOpts{post: true})
	api("POST /api/prefetch", s.handlePrefetch, apiOpts{post: true})
	api("POST /api/bulk/preview", s.handleBulkPreview, apiOpts{post: true})
	api("POST /api/bulk/delete", s.handleBulkDelete, apiOpts{post: true})
	api("GET /api/settings", s.handleSettingsGet, apiOpts{lanOnly: true})
	api("POST /api/settings", s.handleSettingsPost, apiOpts{post: true, lanOnly: true})
	api("POST /api/settings/test-camera", s.handleTestCamera, apiOpts{post: true, lanOnly: true})
	api("POST /api/cert/retry", s.handleCertRetry, apiOpts{post: true, lanOnly: true})
	return s.secure(mux, viaTLS)
}

type apiOpts struct {
	public  bool // reachable without a session (login)
	post    bool // needs the X-Z4-Action header (CSRF protection)
	lanOnly bool // settings are never changed over the Internet
}

func (s *Server) secure(h http.Handler, tls bool) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		hd := w.Header()
		hd.Set("X-Content-Type-Options", "nosniff")
		hd.Set("Referrer-Policy", "no-referrer")
		hd.Set("X-Frame-Options", "DENY")
		hd.Set("Content-Security-Policy", "default-src 'self'; img-src 'self' data: blob:; media-src 'self' blob:; style-src 'self' 'unsafe-inline'; frame-ancestors 'none'")
		defer func() {
			if v := recover(); v != nil {
				if v == http.ErrAbortHandler {
					panic(v)
				}
				log.Printf("内部エラー: %v", v)
				defer func() { _ = recover() }()
				httpErr(w, 500, "内部エラー")
			}
		}()
		if !tls && !isLAN(clientIP(r)) {
			w.Header().Set("Content-Type", "text/plain; charset=utf-8")
			w.WriteHeader(403)
			io.WriteString(w, "外部からは HTTPS のポートをご利用ください。\n")
			return
		}
		if !s.hostOK(r) {
			http.Error(w, "Host が正しくありません", http.StatusBadRequest)
			return
		}
		h.ServeHTTP(w, r)
	})
}

// hostOK blocks DNS rebinding: the Host header must be an IP address, a short or local name, or the
// configured external domain. A page on another domain that is re-pointed at the LAN is refused.
func (s *Server) hostOK(r *http.Request) bool {
	h := strings.ToLower(r.Host)
	if hh, _, err := net.SplitHostPort(h); err == nil {
		h = hh
	}
	h = strings.Trim(h, "[]")
	if net.ParseIP(h) != nil || !strings.Contains(h, ".") {
		return true
	}
	if d := strings.ToLower(s.cfg.Get().External.Domain); d != "" && h == d {
		return true
	}
	for _, suf := range []string{".local", ".lan", ".home.arpa", ".internal"} {
		if strings.HasSuffix(h, suf) {
			return true
		}
	}
	return false
}

func (s *Server) guard(viaTLS bool, o apiOpts, h http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		if o.post {
			if r.Header.Get("X-Z4-Action") == "" {
				httpErr(w, 403, "forbidden")
				return
			}
		}
		if r.Method == http.MethodPost {
			// Cross-site pages cannot set the custom header; also refuse a foreign Origin outright.
			if o := r.Header.Get("Origin"); o != "" {
				if u, err := url.Parse(o); err != nil || u.Host != r.Host {
					httpErr(w, 403, "forbidden")
					return
				}
			}
		}
		if o.lanOnly && !isLAN(clientIP(r)) {
			httpErr(w, 403, "設定は家の中（LAN）からだけ変更できます")
			return
		}
		if !o.public {
			switch res, d := s.authorize(r, viaTLS); res {
			case authOK:
			case authBlocked:
				w.Header().Set("Retry-After", strconv.Itoa(int(d.Seconds())+1))
				httpErr(w, 429, fmt.Sprintf("パスワードを間違えすぎました。%d 分後にもう一度お試しください", int(d.Minutes())+1))
				return
			case authForbiddenPlain:
				httpErr(w, 403, "外部からは HTTPS のポートをご利用ください")
				return
			default:
				httpErr(w, 401, "ログインが必要です")
				return
			}
		}
		h(w, r)
	}
}

func (s *Server) handleLogin(viaTLS bool) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		ip := clientIP(r)
		if !isLAN(ip) && !viaTLS {
			httpErr(w, 403, "外部からは HTTPS のポートをご利用ください")
			return
		}
		key := limiterKey(ip)
		if b, d := s.lim.blocked(key); b {
			w.Header().Set("Retry-After", strconv.Itoa(int(d.Seconds())+1))
			httpErr(w, 429, fmt.Sprintf("パスワードを間違えすぎました。%d 分後にもう一度お試しください", int(d.Minutes())+1))
			return
		}
		var body struct{ Password string }
		if r.Header.Get("X-Z4-Action") == "" {
			httpErr(w, 403, "forbidden")
			return
		}
		if !readJSON(w, r, &body) {
			return
		}
		cfg := s.cfg.Get()
		if !cfg.CheckPassword(body.Password) {
			s.lim.fail(key)
			if b, d := s.lim.blocked(key); b {
				httpErr(w, 429, fmt.Sprintf("パスワードを間違えすぎました。%d 分後にもう一度お試しください", int(d.Minutes())+1))
				return
			}
			httpErr(w, 401, "パスワードが違います")
			return
		}
		s.lim.reset(key)
		exp := time.Now().Add(sessionDays * 24 * time.Hour)
		http.SetCookie(w, &http.Cookie{Name: cookieName, Value: s.sessionToken(exp), Path: "/", Expires: exp,
			HttpOnly: true, Secure: viaTLS, SameSite: http.SameSiteStrictMode})
		writeJSON(w, 200, map[string]any{"ok": true})
	}
}

func (s *Server) handleLogout(w http.ResponseWriter, r *http.Request) {
	http.SetCookie(w, &http.Cookie{Name: cookieName, Value: "", Path: "/", MaxAge: -1, HttpOnly: true, SameSite: http.SameSiteStrictMode})
	writeJSON(w, 200, map[string]any{"ok": true})
}

// ---- Run ----

// Run serves the LAN (HTTP) listener and, when enabled, the Internet-facing HTTPS listener, until ctx ends.
func (s *Server) Run(ctx context.Context) error {
	cfg := s.cfg.Get()
	errc := make(chan error, 2)
	var servers []*http.Server
	lan := &http.Server{Addr: net.JoinHostPort(cfg.Bind, strconv.Itoa(cfg.Port)), Handler: s.Handler(false),
		ReadHeaderTimeout: 10 * time.Second, IdleTimeout: 60 * time.Second}
	ln, err := net.Listen("tcp", lan.Addr)
	if err != nil {
		return fmt.Errorf("ポート %d を開けません（他のソフトが使っていないか確認してください）: %w", cfg.Port, err)
	}
	servers = append(servers, lan)
	go func() { errc <- lan.Serve(ln) }()
	if cfg.External.Enabled {
		cm, err := cert.NewManager(cert.Options{Domain: strings.ToLower(cfg.External.Domain), Token: cfg.External.Token,
			Dir: filepath.Join(s.dir, "cert"), DirectoryURL: cfg.External.DirectoryURL, DuckURL: cfg.External.DuckDNSURL,
			CAFile: cfg.External.CACertFile, IPCheckURL: cfg.External.IPCheckURL, Logf: s.logf})
		if err != nil {
			return err
		}
		s.certM = cm
		cm.Start(ctx)
		ext := &http.Server{Addr: ":" + strconv.Itoa(cfg.External.Port), Handler: s.Handler(true),
			TLSConfig:         &tls.Config{MinVersion: tls.VersionTLS12, GetCertificate: cm.GetCertificate},
			ReadHeaderTimeout: 10 * time.Second, IdleTimeout: 60 * time.Second}
		eln, err := net.Listen("tcp", ext.Addr)
		if err != nil {
			return fmt.Errorf("外部用ポート %d を開けません: %w", cfg.External.Port, err)
		}
		servers = append(servers, ext)
		go func() { errc <- ext.ServeTLS(eln, "", "") }()
	}
	select {
	case <-ctx.Done():
	case err = <-errc:
	}
	for _, sv := range servers {
		c, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		_ = sv.Shutdown(c)
		cancel()
		_ = sv.Close()
	}
	if errors.Is(err, http.ErrServerClosed) {
		err = nil
	}
	return err
}
