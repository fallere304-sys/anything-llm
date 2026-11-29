package cert

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/pem"
	"errors"
	"fmt"
	"io"
	"math/big"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"golang.org/x/crypto/acme"
)

// LetsEncrypt is the production ACME directory.
const LetsEncrypt = "https://acme-v02.api.letsencrypt.org/directory"

// Options configures a Manager.
type Options struct {
	Domain, Token string
	Dir           string // where keys and certificates are stored
	DirectoryURL  string // default: Let's Encrypt
	DuckURL       string // default: DuckDNS
	CAFile        string // extra trusted root for the ACME server (private test CA)
	IPCheckURL    string // "" = no detection
	Propagation   time.Duration
	RenewBefore   time.Duration // default 30 days
	Logf          func(format string, a ...any)
}

// Status is shown on the settings screen.
type Status struct {
	Mode     string    `json:"mode"` // "letsencrypt" | "selfsigned"
	NotAfter time.Time `json:"notAfter"`
	LastErr  string    `json:"lastError"`
	LastTry  time.Time `json:"lastTry"`
	NextTry  time.Time `json:"nextTry"`
	IP       string    `json:"ip"`
	IPAt     time.Time `json:"ipUpdated"`
	IPErr    string    `json:"ipError"`
}

// Manager owns the certificate used by the HTTPS listener.
type Manager struct {
	o    Options
	duck *DuckDNS
	hc   *http.Client

	mu   sync.Mutex
	cur  *tls.Certificate
	st   Status
	kick chan struct{}
}

// NewManager loads what is on disk and creates a self-signed certificate when nothing usable exists.
func NewManager(o Options) (*Manager, error) {
	if o.DirectoryURL == "" {
		o.DirectoryURL = LetsEncrypt
	}
	if o.DuckURL == "" {
		o.DuckURL = DuckURL
	}
	if o.RenewBefore == 0 {
		o.RenewBefore = 30 * 24 * time.Hour
	}
	if o.Propagation == 0 {
		o.Propagation = 15 * time.Second
	}
	if o.Logf == nil {
		o.Logf = func(string, ...any) {}
	}
	if err := os.MkdirAll(o.Dir, 0o700); err != nil {
		return nil, err
	}
	hc := &http.Client{Timeout: 30 * time.Second}
	if o.CAFile != "" {
		pem, err := os.ReadFile(o.CAFile)
		if err != nil {
			return nil, err
		}
		pool := x509.NewCertPool()
		if !pool.AppendCertsFromPEM(pem) {
			return nil, errors.New("CA 証明書を読めません")
		}
		hc.Transport = &http.Transport{TLSClientConfig: &tls.Config{RootCAs: pool}}
	}
	m := &Manager{o: o, hc: hc, kick: make(chan struct{}, 1),
		duck: &DuckDNS{URL: o.DuckURL, Domain: o.Domain, Token: o.Token, HC: &http.Client{Timeout: 15 * time.Second}}}
	if c := m.loadIssued(); c != nil {
		m.cur = c
		m.st.Mode = "letsencrypt"
		m.st.NotAfter = c.Leaf.NotAfter
	} else {
		c, err := m.selfSigned()
		if err != nil {
			return nil, err
		}
		m.cur = c
		m.st.Mode = "selfsigned"
		m.st.NotAfter = c.Leaf.NotAfter
	}
	return m, nil
}

// GetCertificate is the tls.Config callback.
func (m *Manager) GetCertificate(*tls.ClientHelloInfo) (*tls.Certificate, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.cur, nil
}

// Status returns a copy of the current status.
func (m *Manager) Status() Status { m.mu.Lock(); defer m.mu.Unlock(); return m.st }

// Start runs the renewal and DuckDNS-update loops until ctx ends.
func (m *Manager) Start(ctx context.Context) {
	go m.certLoop(ctx)
	go m.ipLoop(ctx)
}

// Retry asks for an immediate new attempt (settings screen button).
func (m *Manager) Retry() {
	select {
	case m.kick <- struct{}{}:
	default:
	}
}

func (m *Manager) needs() bool {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.st.Mode != "letsencrypt" || time.Until(m.st.NotAfter) < m.o.RenewBefore
}

func (m *Manager) certLoop(ctx context.Context) {
	delay := 3 * time.Second // first attempt shortly after start
	fails := 0
	for {
		m.mu.Lock()
		m.st.NextTry = time.Now().Add(delay)
		m.mu.Unlock()
		select {
		case <-ctx.Done():
			return
		case <-m.kick:
		case <-time.After(delay):
		}
		if !m.needs() {
			delay = 12 * time.Hour
			continue
		}
		err := m.Obtain(ctx)
		m.mu.Lock()
		m.st.LastTry = time.Now()
		if err != nil {
			m.st.LastErr = err.Error()
		} else {
			m.st.LastErr = ""
		}
		m.mu.Unlock()
		if err != nil {
			fails++
			// Let's Encrypt limits failed validations (5 per hour): back off 10 min -> 6 h.
			delay = time.Duration(10<<min(fails-1, 5)) * time.Minute
			if delay > 6*time.Hour {
				delay = 6 * time.Hour
			}
			m.o.Logf("証明書の取得に失敗しました（自己署名で動作を続けます）: %v", err)
		} else {
			fails = 0
			delay = 12 * time.Hour
			m.o.Logf("証明書を取得しました（期限 %s）", m.Status().NotAfter.Format("2006-01-02"))
		}
	}
}

func (m *Manager) ipLoop(ctx context.Context) {
	var lastIP string
	var lastUpd time.Time
	for {
		ip := ""
		if m.o.IPCheckURL != "" {
			ip = m.detect(ctx)
		}
		// With a detected address update only when it changed (or every 6 h). Without one, DuckDNS's
		// own detection ("ip=" empty) is used, so update at the regular interval.
		if ip == "" || ip != lastIP || time.Since(lastUpd) > 6*time.Hour {
			err := m.duck.UpdateIP(ctx, ip)
			m.mu.Lock()
			if err != nil {
				m.st.IPErr = err.Error()
			} else {
				m.st.IPErr, m.st.IP, m.st.IPAt = "", ip, time.Now()
				lastIP, lastUpd = ip, time.Now()
			}
			m.mu.Unlock()
		}
		select {
		case <-ctx.Done():
			return
		case <-time.After(30 * time.Minute):
		}
	}
}

// detect asks one IP-echo service for our public IPv4 address ("" when it cannot be had).
func (m *Manager) detect(ctx context.Context) string {
	ctx, cancel := context.WithTimeout(ctx, 8*time.Second)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, m.o.IPCheckURL, nil)
	if err != nil {
		return ""
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		return ""
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(io.LimitReader(resp.Body, 128))
	ip := net.ParseIP(strings.TrimSpace(string(b)))
	if ip == nil || ip.To4() == nil {
		return ""
	}
	return ip.String()
}

// UpdateIPNow performs one DuckDNS address update (tests).
func (m *Manager) UpdateIPNow(ctx context.Context, ip string) error { return m.duck.UpdateIP(ctx, ip) }

func (m *Manager) path(n string) string { return filepath.Join(m.o.Dir, n) }

func writeKey(path string, k *ecdsa.PrivateKey) error {
	der, err := x509.MarshalECPrivateKey(k)
	if err != nil {
		return err
	}
	return os.WriteFile(path, pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: der}), 0o600)
}

func readKey(path string) (*ecdsa.PrivateKey, error) {
	b, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	blk, _ := pem.Decode(b)
	if blk == nil {
		return nil, errors.New("bad key file")
	}
	return x509.ParseECPrivateKey(blk.Bytes)
}

func (m *Manager) loadIssued() *tls.Certificate {
	c, err := tls.LoadX509KeyPair(m.path("cert.pem"), m.path("cert.key"))
	if err != nil {
		return nil
	}
	leaf, err := x509.ParseCertificate(c.Certificate[0])
	if err != nil || time.Now().After(leaf.NotAfter) || leaf.VerifyHostname(m.o.Domain) != nil {
		return nil
	}
	c.Leaf = leaf
	return &c
}

func (m *Manager) selfSigned() (*tls.Certificate, error) {
	if c, err := tls.LoadX509KeyPair(m.path("selfsigned.pem"), m.path("selfsigned.key")); err == nil {
		if leaf, err := x509.ParseCertificate(c.Certificate[0]); err == nil &&
			time.Until(leaf.NotAfter) > 30*24*time.Hour && leaf.VerifyHostname(m.o.Domain) == nil {
			c.Leaf = leaf
			return &c, nil
		}
	}
	k, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return nil, err
	}
	sn, _ := rand.Int(rand.Reader, big.NewInt(1<<62))
	tpl := &x509.Certificate{SerialNumber: sn, Subject: pkix.Name{CommonName: m.o.Domain, Organization: []string{"Z4 Viewer (self-signed)"}},
		NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().AddDate(1, 0, 0),
		KeyUsage: x509.KeyUsageDigitalSignature, ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
		BasicConstraintsValid: true, DNSNames: []string{m.o.Domain, "localhost"}}
	der, err := x509.CreateCertificate(rand.Reader, tpl, tpl, &k.PublicKey, k)
	if err != nil {
		return nil, err
	}
	if err := os.WriteFile(m.path("selfsigned.pem"), pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der}), 0o600); err != nil {
		return nil, err
	}
	if err := writeKey(m.path("selfsigned.key"), k); err != nil {
		return nil, err
	}
	leaf, _ := x509.ParseCertificate(der)
	return &tls.Certificate{Certificate: [][]byte{der}, PrivateKey: k, Leaf: leaf}, nil
}

// Obtain runs one full ACME order for the domain with the DNS-01 challenge.
func (m *Manager) Obtain(ctx context.Context) error {
	ctx, cancel := context.WithTimeout(ctx, 6*time.Minute)
	defer cancel()
	acctKey, err := readKey(m.path("acme-account.key"))
	if err != nil {
		if acctKey, err = ecdsa.GenerateKey(elliptic.P256(), rand.Reader); err != nil {
			return err
		}
		if err := writeKey(m.path("acme-account.key"), acctKey); err != nil {
			return err
		}
	}
	cl := &acme.Client{Key: acctKey, DirectoryURL: m.o.DirectoryURL, HTTPClient: m.hc, UserAgent: "z4viewer"}
	if _, err := cl.Register(ctx, &acme.Account{}, acme.AcceptTOS); err != nil && !errors.Is(err, acme.ErrAccountAlreadyExists) {
		return fmt.Errorf("ACME サーバーに登録できません: %w", err)
	}
	order, err := cl.AuthorizeOrder(ctx, acme.DomainIDs(m.o.Domain))
	if err != nil {
		return fmt.Errorf("証明書の注文に失敗しました: %w", err)
	}
	defer func() { _ = m.duck.ClearTXT(context.Background()) }()
	for _, u := range order.AuthzURLs {
		az, err := cl.GetAuthorization(ctx, u)
		if err != nil {
			return err
		}
		if az.Status == acme.StatusValid {
			continue
		}
		var ch *acme.Challenge
		for _, c := range az.Challenges {
			if c.Type == "dns-01" {
				ch = c
			}
		}
		if ch == nil {
			return errors.New("dns-01 の確認方法が提示されませんでした")
		}
		val, err := cl.DNS01ChallengeRecord(ch.Token)
		if err != nil {
			return err
		}
		if err := m.duck.SetTXT(ctx, val); err != nil {
			return err
		}
		select { // DuckDNS publishes the TXT record quickly; give the name servers a moment
		case <-time.After(m.o.Propagation):
		case <-ctx.Done():
			return ctx.Err()
		}
		if _, err := cl.Accept(ctx, ch); err != nil {
			return err
		}
		if _, err := cl.WaitAuthorization(ctx, az.URI); err != nil {
			return fmt.Errorf("ドメインの確認に失敗しました: %w", err)
		}
	}
	finalize := order.FinalizeURL
	if _, err = cl.WaitOrder(ctx, order.URI); err != nil {
		return err
	}
	certKey, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return err
	}
	csr, err := x509.CreateCertificateRequest(rand.Reader, &x509.CertificateRequest{DNSNames: []string{m.o.Domain}}, certKey)
	if err != nil {
		return err
	}
	chain, _, err := cl.CreateOrderCert(ctx, finalize, csr, true)
	if err != nil {
		// Some servers (Pebble) answer the finalize request without a Location header, which the
		// helper needs for polling. The order was still finalized: poll it by its own URL.
		o, werr := cl.WaitOrder(ctx, order.URI)
		if werr != nil || o.CertURL == "" {
			return fmt.Errorf("証明書を受け取れません: %w", err)
		}
		if chain, err = cl.FetchCert(ctx, o.CertURL, true); err != nil {
			return fmt.Errorf("証明書を受け取れません: %w", err)
		}
	}
	var pemBytes []byte
	for _, der := range chain {
		pemBytes = append(pemBytes, pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der})...)
	}
	if err := writeKey(m.path("cert.key"), certKey); err != nil {
		return err
	}
	if err := os.WriteFile(m.path("cert.pem"), pemBytes, 0o600); err != nil {
		return err
	}
	leaf, err := x509.ParseCertificate(chain[0])
	if err != nil {
		return err
	}
	m.mu.Lock()
	m.cur = &tls.Certificate{Certificate: chain, PrivateKey: certKey, Leaf: leaf}
	m.st.Mode, m.st.NotAfter = "letsencrypt", leaf.NotAfter
	m.mu.Unlock()
	return nil
}
