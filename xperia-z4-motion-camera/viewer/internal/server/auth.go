package server

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"fmt"
	"net"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"time"

	"z4viewer/internal/camera"
)

const (
	maxFails    = 5
	blockFor    = 15 * time.Minute
	cookieName  = "z4s"
	sessionDays = 30
)

type failRec struct {
	n     int
	last  time.Time
	until time.Time
}

// limiter blocks a client address for 15 minutes after 5 wrong passwords.
type limiter struct {
	mu  sync.Mutex
	m   map[string]*failRec
	now func() time.Time
}

func newLimiter() *limiter { return &limiter{m: map[string]*failRec{}, now: time.Now} }

func (l *limiter) blocked(key string) (bool, time.Duration) {
	l.mu.Lock()
	defer l.mu.Unlock()
	f := l.m[key]
	if f == nil {
		return false, 0
	}
	if d := f.until.Sub(l.now()); d > 0 {
		return true, d
	}
	return false, 0
}

func (l *limiter) fail(key string) {
	l.mu.Lock()
	defer l.mu.Unlock()
	now := l.now()
	if len(l.m) > 4096 { // bounded memory
		for k, f := range l.m {
			if now.After(f.until) && now.Sub(f.last) > blockFor {
				delete(l.m, k)
			}
		}
	}
	f := l.m[key]
	if f == nil {
		f = &failRec{}
		l.m[key] = f
	}
	if now.Sub(f.last) > blockFor && now.After(f.until) {
		f.n = 0
	}
	f.n++
	f.last = now
	if f.n >= maxFails {
		f.until = now.Add(blockFor)
		f.n = 0
	}
}

func (l *limiter) reset(key string) {
	l.mu.Lock()
	delete(l.m, key)
	l.mu.Unlock()
}

// clientIP returns the address of the TCP peer. Forwarding headers are never trusted: the viewer
// is reached directly (port forwarding), so a header could only be forged.
func clientIP(r *http.Request) net.IP {
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		host = r.RemoteAddr
	}
	if i := strings.IndexByte(host, '%'); i >= 0 {
		host = host[:i]
	}
	ip := net.ParseIP(host)
	if ip4 := ip.To4(); ip4 != nil {
		return ip4
	}
	return ip
}

func limiterKey(ip net.IP) string {
	if ip.To4() == nil && len(ip) == net.IPv6len {
		return ip.Mask(net.CIDRMask(64, 128)).String() // one household owns a whole /64
	}
	return ip.String()
}

func isLAN(ip net.IP) bool { return ip != nil && camera.IsPrivateIP(ip) }

func (s *Server) sessionToken(expiry time.Time) string {
	cfg := s.cfg.Get()
	e := strconv.FormatInt(expiry.Unix(), 10)
	mac := hmac.New(sha256.New, []byte(cfg.SessionSecret))
	// binding the password hash makes a password change end every session
	fmt.Fprintf(mac, "%s|%s", e, cfg.External.PasswordHash)
	return base64.RawURLEncoding.EncodeToString([]byte(e)) + "." + hex.EncodeToString(mac.Sum(nil))
}

func (s *Server) validSession(tok string) bool {
	a, _, ok := strings.Cut(tok, ".")
	if !ok {
		return false
	}
	eb, err := base64.RawURLEncoding.DecodeString(a)
	if err != nil {
		return false
	}
	sec, err := strconv.ParseInt(string(eb), 10, 64)
	if err != nil || time.Now().Unix() > sec {
		return false
	}
	return hmac.Equal([]byte(tok), []byte(s.sessionToken(time.Unix(sec, 0))))
}

type authResult int

const (
	authOK authResult = iota
	authNeedLogin
	authBlocked
	authForbiddenPlain // plain HTTP from the Internet
)

// authorize decides whether the request may use the API.
func (s *Server) authorize(r *http.Request, viaTLS bool) (authResult, time.Duration) {
	ip := clientIP(r)
	cfg := s.cfg.Get()
	lan := isLAN(ip)
	if !lan && !viaTLS {
		return authForbiddenPlain, 0
	}
	if lan && !cfg.LANPassword {
		return authOK, 0
	}
	key := limiterKey(ip)
	if b, d := s.lim.blocked(key); b {
		return authBlocked, d
	}
	if cfg.External.PasswordHash == "" {
		return authNeedLogin, 0 // no password set: nothing can be accepted from outside
	}
	if c, err := r.Cookie(cookieName); err == nil && s.validSession(c.Value) {
		return authOK, 0
	}
	if _, pw, ok := r.BasicAuth(); ok { // for curl and simple tools
		if cfg.CheckPassword(pw) {
			s.lim.reset(key)
			return authOK, 0
		}
		s.lim.fail(key)
		if b, d := s.lim.blocked(key); b {
			return authBlocked, d
		}
	}
	return authNeedLogin, 0
}
