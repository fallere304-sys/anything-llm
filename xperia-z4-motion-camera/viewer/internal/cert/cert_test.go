package cert

import (
	"bytes"
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestSelfSignedFallbackAndReuse(t *testing.T) {
	dir := t.TempDir()
	m, err := NewManager(Options{Domain: "example.duckdns.org", Token: "t", Dir: dir})
	if err != nil {
		t.Fatal(err)
	}
	if m.Status().Mode != "selfsigned" {
		t.Fatal("最初は自己署名のはず")
	}
	c, _ := m.GetCertificate(nil)
	if c.Leaf.VerifyHostname("example.duckdns.org") != nil {
		t.Fatal("自己署名証明書がドメインに合っていません")
	}
	m2, _ := NewManager(Options{Domain: "example.duckdns.org", Token: "t", Dir: dir})
	c2, _ := m2.GetCertificate(nil)
	if c2.Leaf.SerialNumber.Cmp(c.Leaf.SerialNumber) != 0 {
		t.Fatal("再起動で自己署名証明書が変わりました（ブラウザの例外が毎回必要になります）")
	}
	// another domain: a new one
	m3, _ := NewManager(Options{Domain: "other.duckdns.org", Token: "t", Dir: dir})
	c3, _ := m3.GetCertificate(nil)
	if c3.Leaf.VerifyHostname("other.duckdns.org") != nil {
		t.Fatal("ドメイン変更に追従しません")
	}
}

func TestDuckDNSRequests(t *testing.T) {
	var mu sync.Mutex
	var got []string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		got = append(got, r.URL.RawQuery)
		mu.Unlock()
		if r.URL.Query().Get("token") != "secret-token" {
			io.WriteString(w, "KO")
			return
		}
		io.WriteString(w, "OK")
	}))
	defer srv.Close()
	d := &DuckDNS{URL: srv.URL, Domain: "Example.duckdns.org", Token: "secret-token"}
	if err := d.UpdateIP(context.Background(), ""); err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(got[0], "domains=example") || strings.Contains(got[0], "duckdns.org") || !strings.Contains(got[0], "ip=") {
		t.Fatalf("ip= 空の更新: %s", got[0])
	}
	if err := d.SetTXT(context.Background(), "abc"); err != nil || !strings.Contains(got[1], "txt=abc") {
		t.Fatalf("TXT: %v %s", err, got[1])
	}
	bad := &DuckDNS{URL: srv.URL, Domain: "example.duckdns.org", Token: "wrong-token-123"}
	err := bad.UpdateIP(context.Background(), "")
	if err == nil || strings.Contains(err.Error(), "wrong-token-123") {
		t.Fatalf("失敗時のエラー（トークンを含めない）: %v", err)
	}
	srv.Close()
	err = d.UpdateIP(context.Background(), "")
	if err == nil || strings.Contains(err.Error(), "secret-token") {
		t.Fatalf("接続失敗のエラーにトークンが含まれる: %v", err)
	}
}

func TestIPDetectionFallsBackToEmpty(t *testing.T) {
	ok := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { io.WriteString(w, "203.0.113.77\n") }))
	defer ok.Close()
	bad := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { io.WriteString(w, "<html>oops</html>") }))
	defer bad.Close()
	m := &Manager{o: Options{IPCheckURL: ok.URL}}
	if ip := m.detect(context.Background()); ip != "203.0.113.77" {
		t.Fatalf("IP 検出: %q", ip)
	}
	m.o.IPCheckURL = bad.URL
	if ip := m.detect(context.Background()); ip != "" {
		t.Fatalf("不正な応答: %q", ip)
	}
	m.o.IPCheckURL = "http://127.0.0.1:1/"
	if ip := m.detect(context.Background()); ip != "" {
		t.Fatalf("接続不可: %q", ip)
	}
}

func startProc(t *testing.T, dir string, env []string, name string, args ...string) {
	t.Helper()
	cmd := exec.Command(filepath.Join(dir, name), args...)
	cmd.Env = append(os.Environ(), env...)
	var out bytes.Buffer
	cmd.Stdout, cmd.Stderr = &out, &out
	if err := cmd.Start(); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = cmd.Process.Kill(); _, _ = cmd.Process.Wait() })
}

func waitPort(t *testing.T, addr string) {
	t.Helper()
	for i := 0; i < 100; i++ {
		if c, err := net.Dial("tcp", addr); err == nil {
			c.Close()
			return
		}
		time.Sleep(100 * time.Millisecond)
	}
	t.Fatalf("%s が起動しません", addr)
}

// TestPebbleDNS01 runs the real ACME flow against Pebble (a Let's Encrypt test server) with the
// DNS-01 challenge. DuckDNS is replaced by a small stand-in that writes the TXT record into
// pebble-challtestsrv's DNS server. Set Z4_PEBBLE_DIR to a folder with the pebble and
// pebble-challtestsrv binaries, pebble.minica.pem, cert.pem and key.pem.
func TestPebbleDNS01(t *testing.T) {
	pdir := os.Getenv("Z4_PEBBLE_DIR")
	if pdir == "" {
		t.Skip("Z4_PEBBLE_DIR が未設定のためスキップ（Pebble が必要）")
	}
	work := t.TempDir()
	cfg := fmt.Sprintf(`{"pebble":{"listenAddress":"127.0.0.1:14000","managementListenAddress":"127.0.0.1:15000",
	"certificate":%q,"privateKey":%q,"httpPort":5002,"tlsPort":5001,"ocspResponderURL":"","externalAccountBindingRequired":false,
	"retryAfter":{"authz":1,"order":1},"keyAlgorithm":"ecdsa","profiles":{"default":{"description":"d","validityPeriod":7776000}}}}`,
		filepath.Join(pdir, "cert.pem"), filepath.Join(pdir, "key.pem"))
	cfgPath := filepath.Join(work, "pebble.json")
	os.WriteFile(cfgPath, []byte(cfg), 0o600)
	startProc(t, pdir, nil, "pebble-challtestsrv", "-http01", "", "-https01", "", "-tlsalpn01", "", "-doh", "", "-dnsserver", "127.0.0.1:8053", "-management", "127.0.0.1:8055")
	waitPort(t, "127.0.0.1:8055")
	startProc(t, pdir, []string{"PEBBLE_VA_NOSLEEP=1"}, "pebble", "-config", cfgPath, "-dnsserver", "127.0.0.1:8053")
	waitPort(t, "127.0.0.1:14000")

	// stand-in for DuckDNS: the TXT value goes to the test DNS server
	const domain = "viewer-test.duckdns.org"
	var setCalls, clearCalls int
	duck := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		q := r.URL.Query()
		if q.Get("token") != "test-token" || q.Get("domains") != "viewer-test" {
			io.WriteString(w, "KO")
			return
		}
		host := "_acme-challenge." + domain + "."
		if q.Get("clear") == "true" {
			clearCalls++
			b, _ := json.Marshal(map[string]string{"host": host})
			http.Post("http://127.0.0.1:8055/clear-txt", "application/json", bytes.NewReader(b))
		} else if v := q.Get("txt"); v != "" {
			setCalls++
			b, _ := json.Marshal(map[string]string{"host": host, "value": v})
			http.Post("http://127.0.0.1:8055/set-txt", "application/json", bytes.NewReader(b))
		}
		io.WriteString(w, "OK")
	}))
	defer duck.Close()

	opts := Options{Domain: domain, Token: "test-token", Dir: filepath.Join(work, "cert"), DirectoryURL: "https://127.0.0.1:14000/dir",
		DuckURL: duck.URL, CAFile: filepath.Join(pdir, "pebble.minica.pem"), Propagation: 500 * time.Millisecond, Logf: t.Logf}

	// 1) wrong token: the order fails, the viewer keeps running on the self-signed certificate
	bad := opts
	bad.Token = "wrong"
	mb, err := NewManager(bad)
	if err != nil {
		t.Fatal(err)
	}
	if err := mb.Obtain(context.Background()); err == nil {
		t.Fatal("トークンが違うのに取得できました")
	}
	if c, _ := mb.GetCertificate(nil); c == nil || mb.Status().Mode != "selfsigned" {
		t.Fatal("失敗時に自己署名で動き続けられません")
	}

	// 2) real order
	m, err := NewManager(opts)
	if err != nil {
		t.Fatal(err)
	}
	if err := m.Obtain(context.Background()); err != nil {
		t.Fatalf("Pebble からの取得に失敗: %v", err)
	}
	st := m.Status()
	if st.Mode != "letsencrypt" || time.Until(st.NotAfter) < 80*24*time.Hour {
		t.Fatalf("状態: %+v", st)
	}
	if setCalls < 1 || clearCalls < 1 {
		t.Fatalf("TXT の設定・削除が呼ばれていません: set=%d clear=%d", setCalls, clearCalls)
	}
	// the certificate chains to Pebble's root and fits the name
	hc := &http.Client{Transport: &http.Transport{TLSClientConfig: &tls.Config{RootCAs: mustPool(t, filepath.Join(pdir, "pebble.minica.pem"))}}}
	resp, err := hc.Get("https://127.0.0.1:15000/roots/0")
	if err != nil {
		t.Fatal(err)
	}
	rootPEM, _ := io.ReadAll(resp.Body)
	resp.Body.Close()
	roots := x509.NewCertPool()
	roots.AppendCertsFromPEM(rootPEM)
	c, _ := m.GetCertificate(nil)
	inter := x509.NewCertPool()
	for _, der := range c.Certificate[1:] {
		if ic, err := x509.ParseCertificate(der); err == nil {
			inter.AddCert(ic)
		}
	}
	if _, err := c.Leaf.Verify(x509.VerifyOptions{DNSName: domain, Roots: roots, Intermediates: inter}); err != nil {
		t.Fatalf("証明書の検証に失敗: %v", err)
	}
	// 3) it is used by a TLS server and survives a restart (loaded from disk, no new order)
	ln, _ := tls.Listen("tcp", "127.0.0.1:0", &tls.Config{GetCertificate: m.GetCertificate})
	go func() {
		for {
			cn, err := ln.Accept()
			if err != nil {
				return
			}
			go func() { _ = cn.(*tls.Conn).Handshake(); cn.Close() }()
		}
	}()
	defer ln.Close()
	cc, err := tls.Dial("tcp", ln.Addr().String(), &tls.Config{ServerName: domain, RootCAs: roots})
	if err != nil {
		t.Fatalf("取得した証明書で TLS 接続できません: %v", err)
	}
	cc.Close()
	m2, _ := NewManager(opts)
	if m2.Status().Mode != "letsencrypt" {
		t.Fatal("再起動後に取得済みの証明書を使いません")
	}
	if m2.needs() {
		t.Fatal("期限が十分にあるのに更新しようとします")
	}
	m2.o.RenewBefore = 100 * 24 * time.Hour
	if !m2.needs() {
		t.Fatal("期限が近いのに更新しようとしません")
	}
}

func mustPool(t *testing.T, path string) *x509.CertPool {
	b, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	p := x509.NewCertPool()
	p.AppendCertsFromPEM(b)
	return p
}
