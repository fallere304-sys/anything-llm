// Package camera talks to one Z4 MotionCam. Only a fixed set of paths can be requested, the
// recording name is validated, redirects are refused and connections to public addresses are
// refused (SSRF guard), so a request from the browser can never be turned into "fetch any URL".
package camera

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"regexp"
	"strings"
	"syscall"
	"time"
)

var nameRe = regexp.MustCompile(`^(\d{8})_(\d{6})(_\d+)?\.mp4$`)

// ValidName reports whether name looks like a recording file name (yyyyMMdd_HHmmss(_n).mp4).
func ValidName(name string) bool { return nameRe.MatchString(name) }

// StartTime parses the start time from a recording name. The clock is the camera's clock,
// offsetMin minutes east of UTC (Japan: 540). A fixed zone is used so that no tz database is needed.
func StartTime(name string, offsetMin int) (time.Time, bool) {
	m := nameRe.FindStringSubmatch(name)
	if m == nil {
		return time.Time{}, false
	}
	loc := time.FixedZone("cam", offsetMin*60)
	t, err := time.ParseInLocation("20060102150405", m[1]+m[2], loc)
	return t, err == nil
}

// Rec is one entry of /api/recordings.
type Rec struct {
	Name     string `json:"name"`
	Size     int64  `json:"size"`
	Duration int64  `json:"duration"` // ms, -1 = unknown
	Modified int64  `json:"modified"`
}

// allowedAddr lets only loopback, private and link-local LAN addresses through.
func allowedAddr(ip net.IP) bool {
	return ip.IsLoopback() || ip.IsPrivate()
}

// IsPrivateIP is used by the web server too (LAN or not).
func IsPrivateIP(ip net.IP) bool {
	if ip4 := ip.To4(); ip4 != nil {
		ip = ip4
	}
	return ip.IsLoopback() || ip.IsPrivate() || ip.IsLinkLocalUnicast()
}

func guard(network, address string, _ syscall.RawConn) error {
	host, _, err := net.SplitHostPort(address)
	if err != nil {
		return err
	}
	ip := net.ParseIP(host)
	if ip == nil || !allowedAddr(ip) {
		return fmt.Errorf("カメラのアドレスは LAN 内のものに限ります (%s)", host)
	}
	return nil
}

// Client is a connection to one camera.
type Client struct {
	base   string
	api    *http.Client // short timeouts
	stream *http.Client // no overall timeout (bodies are streamed)
}

// New makes a client for host ("192.168.10.21:8080").
func New(host string) *Client {
	d := &net.Dialer{Timeout: 5 * time.Second, Control: guard}
	tr := func() *http.Transport {
		return &http.Transport{
			DialContext: d.DialContext, ResponseHeaderTimeout: 15 * time.Second,
			MaxIdleConns: 4, IdleConnTimeout: 20 * time.Second, Proxy: nil,
		}
	}
	noRedirect := func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }
	return &Client{
		base:   "http://" + strings.TrimSpace(host),
		api:    &http.Client{Transport: tr(), Timeout: 20 * time.Second, CheckRedirect: noRedirect},
		stream: &http.Client{Transport: tr(), CheckRedirect: noRedirect},
	}
}

func (c *Client) get(ctx context.Context, hc *http.Client, path string, hdr http.Header) (*http.Response, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, c.base+path, nil)
	if err != nil {
		return nil, err
	}
	for k, v := range hdr {
		req.Header[k] = v
	}
	resp, err := hc.Do(req)
	if err != nil {
		return nil, err
	}
	if resp.StatusCode/100 == 3 {
		resp.Body.Close()
		return nil, errors.New("カメラがリダイレクトを返しました")
	}
	return resp, nil
}

func (c *Client) getJSON(ctx context.Context, path string, v any) error {
	resp, err := c.get(ctx, c.api, path, nil)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		return fmt.Errorf("カメラの応答 %d", resp.StatusCode)
	}
	return json.NewDecoder(io.LimitReader(resp.Body, 64<<20)).Decode(v)
}

// Status returns the parsed /api/status (unknown fields are kept in the map).
func (c *Client) Status(ctx context.Context) (map[string]any, error) {
	m := map[string]any{}
	return m, c.getJSON(ctx, "/api/status", &m)
}

// Recordings returns /api/recordings, newest first as the camera sends it.
func (c *Client) Recordings(ctx context.Context) ([]Rec, error) {
	var recs []Rec
	if err := c.getJSON(ctx, "/api/recordings", &recs); err != nil {
		return nil, err
	}
	out := recs[:0]
	for _, r := range recs {
		if ValidName(r.Name) {
			out = append(out, r)
		}
	}
	return out, nil
}

// Rec opens /rec/<name> (Range passed through). The caller closes the body.
func (c *Client) Rec(ctx context.Context, name, rangeHdr string) (*http.Response, error) {
	if !ValidName(name) {
		return nil, errors.New("録画名が正しくありません")
	}
	h := http.Header{}
	if rangeHdr != "" {
		h.Set("Range", rangeHdr)
	}
	return c.get(ctx, c.stream, "/rec/"+name, h)
}

// Thumb opens /thumb/<name>.
func (c *Client) Thumb(ctx context.Context, name string) (*http.Response, error) {
	if !ValidName(name) {
		return nil, errors.New("録画名が正しくありません")
	}
	return c.get(ctx, c.api, "/thumb/"+name, nil)
}

// Snapshot opens /snapshot.jpg.
func (c *Client) Snapshot(ctx context.Context) (*http.Response, error) {
	return c.get(ctx, c.api, "/snapshot.jpg", nil)
}

// Stream opens /stream.mjpg.
func (c *Client) Stream(ctx context.Context) (*http.Response, error) {
	return c.get(ctx, c.stream, "/stream.mjpg", nil)
}

func (c *Client) post(ctx context.Context, path, action, ctype, body string) ([]byte, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, c.base+path, strings.NewReader(body))
	if err != nil {
		return nil, err
	}
	req.Header.Set("X-Z4-Action", action)
	req.Header.Set("Content-Type", ctype)
	resp, err := c.api.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(io.LimitReader(resp.Body, 16<<20))
	if resp.StatusCode == 401 || resp.StatusCode == 429 {
		return nil, pinError(resp.StatusCode, b)
	}
	if resp.StatusCode != 200 {
		return nil, fmt.Errorf("カメラの応答 %d", resp.StatusCode)
	}
	return b, nil
}

// Delete asks the camera to delete the named recordings.
func (c *Client) Delete(ctx context.Context, names []string) (deleted, failed []string, err error) {
	for _, n := range names {
		if !ValidName(n) {
			return nil, nil, errors.New("録画名が正しくありません")
		}
	}
	b, err := c.post(ctx, "/api/delete", "delete", "text/plain; charset=utf-8", strings.Join(names, "\n"))
	if err != nil {
		return nil, nil, err
	}
	var r struct {
		Deleted []string `json:"deleted"`
		Failed  []string `json:"failed"`
	}
	if err := json.Unmarshal(b, &r); err != nil {
		return nil, nil, err
	}
	return r.Deleted, r.Failed, nil
}

// PinError is the camera's refusal to switch monitoring without (or with a wrong) kiosk PIN:
// Code is pin_required, pin_wrong (HTTP 401) or pin_locked (HTTP 429, after repeated wrong PINs).
type PinError struct {
	Code   string
	Status int
}

func (e *PinError) Error() string { return e.Code }

func pinError(status int, body []byte) *PinError {
	var v struct{ Error string }
	_ = json.Unmarshal(body, &v)
	code := v.Error
	switch code {
	case "pin_required", "pin_wrong", "pin_locked":
	default:
		code = "pin_required"
		if status == 429 {
			code = "pin_locked"
		}
	}
	if code == "pin_locked" {
		status = 429
	} else {
		status = 401
	}
	return &PinError{Code: code, Status: status}
}

// SetMonitoring turns motion monitoring on or off. A camera whose kiosk is on needs its PIN (pin): without
// it, or with a wrong one, the error is a *PinError. The PIN is only passed through; it is never stored or logged.
func (c *Client) SetMonitoring(ctx context.Context, on bool, pin string) error {
	v := url.Values{"on": {fmt.Sprint(on)}}
	if pin != "" {
		v.Set("pin", pin)
	}
	_, err := c.post(ctx, "/api/monitoring", "monitoring", "application/x-www-form-urlencoded", v.Encode())
	return err
}
