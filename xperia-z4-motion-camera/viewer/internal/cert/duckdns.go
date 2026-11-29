// Package cert publishes the viewer under a DuckDNS name: it keeps the DuckDNS A record up to date,
// obtains a Let's Encrypt certificate with the DNS-01 challenge (TXT record via DuckDNS), renews it,
// and falls back to a self-signed certificate while no real one is available.
package cert

import (
	"context"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"time"
)

// DuckURL is the production DuckDNS update endpoint.
const DuckURL = "https://www.duckdns.org/update"

// DuckDNS is a minimal client of the DuckDNS update API.
type DuckDNS struct {
	URL, Domain, Token string
	HC                 *http.Client
}

func (d *DuckDNS) sub() string {
	return strings.TrimSuffix(strings.ToLower(strings.TrimSpace(d.Domain)), ".duckdns.org")
}

func (d *DuckDNS) call(ctx context.Context, extra url.Values) (string, error) {
	q := url.Values{"domains": {d.sub()}, "token": {d.Token}}
	for k, v := range extra {
		q[k] = v
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, d.URL+"?"+q.Encode(), nil)
	if err != nil {
		return "", err
	}
	hc := d.HC
	if hc == nil {
		hc = &http.Client{Timeout: 15 * time.Second}
	}
	resp, err := hc.Do(req)
	if err != nil {
		// never include the URL: it carries the token
		return "", fmt.Errorf("DuckDNS に接続できません")
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(io.LimitReader(resp.Body, 4096))
	body := strings.TrimSpace(string(b))
	if resp.StatusCode != 200 || !strings.HasPrefix(body, "OK") {
		return body, fmt.Errorf("DuckDNS が拒否しました（ドメイン名とトークンを確認）")
	}
	return body, nil
}

// UpdateIP points the name at ip; "" lets DuckDNS use the address the request came from.
func (d *DuckDNS) UpdateIP(ctx context.Context, ip string) error {
	_, err := d.call(ctx, url.Values{"ip": {ip}})
	return err
}

// SetTXT sets the TXT record (the ACME DNS-01 value).
func (d *DuckDNS) SetTXT(ctx context.Context, v string) error {
	_, err := d.call(ctx, url.Values{"txt": {v}, "verbose": {"true"}})
	return err
}

// ClearTXT removes the TXT record.
func (d *DuckDNS) ClearTXT(ctx context.Context) error {
	_, err := d.call(ctx, url.Values{"txt": {"removed"}, "clear": {"true"}})
	return err
}
