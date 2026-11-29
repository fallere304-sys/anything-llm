// Package config holds the viewer settings stored in a JSON file.
package config

import (
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"sync"

	"golang.org/x/crypto/bcrypt"
)

// Camera is one Z4 MotionCam on the LAN.
type Camera struct {
	ID   string `json:"id"`
	Name string `json:"name"`
	Host string `json:"host"` // "192.168.10.21:8080"
}

// External controls publishing the viewer to the internet (DuckDNS + port forwarding).
type External struct {
	Enabled      bool   `json:"enabled"`
	Domain       string `json:"domain"` // example.duckdns.org
	Token        string `json:"token"`  // DuckDNS token (secret)
	Port         int    `json:"port"`   // HTTPS port that the router forwards
	PasswordHash string `json:"passwordHash"`
	IPCheckURL   string `json:"ipCheckUrl"` // "" disables detection (DuckDNS then uses the request source)
	// Test hooks (not shown in the UI): a private ACME directory (Pebble) and DuckDNS-compatible endpoint.
	DirectoryURL string `json:"directoryUrl,omitempty"`
	DuckDNSURL   string `json:"duckdnsUrl,omitempty"`
	CACertFile   string `json:"caCertFile,omitempty"`
}

// Archive copies recordings from the cameras to this computer.
type Archive struct {
	Enabled  bool    `json:"enabled"`
	Dir      string  `json:"dir"`
	KeepDays int     `json:"keepDays"`
	MaxGB    float64 `json:"maxGB"`
}

// Cache is the read-ahead cache for recordings.
type Cache struct {
	Dir   string `json:"dir"`
	MaxMB int    `json:"maxMB"`
}

// Config is the whole settings file.
type Config struct {
	Port            int      `json:"port"` // LAN HTTP port
	Bind            string   `json:"bind"` // "" = all interfaces
	PollSeconds     int      `json:"pollSeconds"`
	CameraUTCOffset int      `json:"cameraUtcOffsetMinutes"` // clock of the camera files (Japan = 540)
	LANPassword     bool     `json:"lanPassword"`            // ask for the password on the LAN too
	Cameras         []Camera `json:"cameras"`
	External        External `json:"external"`
	Archive         Archive  `json:"archive"`
	Cache           Cache    `json:"cache"`
	SessionSecret   string   `json:"sessionSecret"`
}

var idRe = regexp.MustCompile(`^[a-z0-9_-]{1,32}$`)
var domainRe = regexp.MustCompile(`^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+$`)

// Default returns the first-run configuration (no cameras, nothing published, archive off).
func Default(dataDir string) Config {
	return Config{
		Port: 8090, PollSeconds: 45, CameraUTCOffset: 540,
		External: External{Port: 40443, IPCheckURL: "https://api.ipify.org"},
		Archive:  Archive{Dir: filepath.Join(dataDir, "archive"), KeepDays: 30, MaxGB: 50},
		Cache:    Cache{Dir: filepath.Join(dataDir, "cache"), MaxMB: 512},
	}
}

// Normalize fills in defaults for empty values.
func (c *Config) Normalize(dataDir string) {
	d := Default(dataDir)
	if c.Port == 0 {
		c.Port = d.Port
	}
	if c.PollSeconds <= 0 {
		c.PollSeconds = d.PollSeconds
	}
	if c.External.Port == 0 {
		c.External.Port = d.External.Port
	}
	if c.Archive.Dir == "" {
		c.Archive.Dir = d.Archive.Dir
	}
	if c.Archive.KeepDays <= 0 {
		c.Archive.KeepDays = d.Archive.KeepDays
	}
	if c.Archive.MaxGB <= 0 {
		c.Archive.MaxGB = d.Archive.MaxGB
	}
	if c.Cache.Dir == "" {
		c.Cache.Dir = d.Cache.Dir
	}
	if c.Cache.MaxMB <= 0 {
		c.Cache.MaxMB = d.Cache.MaxMB
	}
	if c.SessionSecret == "" {
		b := make([]byte, 32)
		_, _ = rand.Read(b)
		c.SessionSecret = hex.EncodeToString(b)
	}
	for i := range c.Cameras {
		if c.Cameras[i].ID == "" {
			c.Cameras[i].ID = c.freeID()
		}
	}
}

func (c *Config) freeID() string {
	for i := 1; ; i++ {
		id := fmt.Sprintf("cam%d", i)
		used := false
		for _, cam := range c.Cameras {
			if cam.ID == id {
				used = true
			}
		}
		if !used {
			return id
		}
	}
}

// Validate checks values that come from the settings screen.
func (c *Config) Validate() error {
	if c.Port < 1 || c.Port > 65535 {
		return errors.New("ポート番号が正しくありません")
	}
	if c.PollSeconds < 5 || c.PollSeconds > 3600 {
		return errors.New("カメラの確認間隔は 5〜3600 秒にしてください")
	}
	seen := map[string]bool{}
	for _, cam := range c.Cameras {
		if !idRe.MatchString(cam.ID) || seen[cam.ID] {
			return fmt.Errorf("カメラ ID が正しくありません: %q", cam.ID)
		}
		seen[cam.ID] = true
		if strings.TrimSpace(cam.Name) == "" {
			return errors.New("カメラの名前を入力してください")
		}
		if err := ValidateHost(cam.Host); err != nil {
			return fmt.Errorf("カメラ「%s」: %w", cam.Name, err)
		}
	}
	if c.External.Enabled {
		if !domainRe.MatchString(strings.ToLower(c.External.Domain)) {
			return errors.New("DuckDNS のドメイン（例: example.duckdns.org）を入力してください")
		}
		if strings.TrimSpace(c.External.Token) == "" {
			return errors.New("DuckDNS のトークンを入力してください")
		}
		if c.External.Port < 1 || c.External.Port > 65535 || c.External.Port == c.Port {
			return errors.New("外部ポートが正しくありません（LAN 用ポートとは別の番号にしてください）")
		}
		if c.External.PasswordHash == "" {
			return errors.New("外部公開にはパスワードが必須です")
		}
	}
	if c.Archive.Enabled {
		if c.Archive.KeepDays < 1 || c.Archive.MaxGB <= 0 {
			return errors.New("保存期間と容量の上限を入力してください")
		}
	}
	if c.Cache.MaxMB < 32 {
		return errors.New("先読みキャッシュは 32MB 以上にしてください")
	}
	return nil
}

// ValidateHost accepts "host" or "host:port" only (no scheme, no path).
func ValidateHost(h string) error {
	h = strings.TrimSpace(h)
	if h == "" || strings.ContainsAny(h, "/\\?#@ ") {
		return errors.New("アドレスは 192.168.10.21:8080 のように入力してください")
	}
	host, port, err := net.SplitHostPort(h)
	if err != nil {
		host, port = h, "80"
		if strings.Contains(h, ":") && net.ParseIP(h) == nil {
			return errors.New("アドレスの形式が正しくありません")
		}
	}
	if host == "" {
		return errors.New("アドレスが空です")
	}
	var p int
	if _, err := fmt.Sscanf(port, "%d", &p); err != nil || p < 1 || p > 65535 {
		return errors.New("ポート番号が正しくありません")
	}
	return nil
}

// SetPassword stores a bcrypt hash of the external password.
func (c *Config) SetPassword(pw string) error {
	if len([]rune(pw)) < 8 {
		return errors.New("パスワードは 8 文字以上にしてください")
	}
	h, err := bcrypt.GenerateFromPassword([]byte(pw), bcrypt.DefaultCost)
	if err != nil {
		return err
	}
	c.External.PasswordHash = string(h)
	return nil
}

// CheckPassword reports whether pw matches the stored hash.
func (c *Config) CheckPassword(pw string) bool {
	if c.External.PasswordHash == "" {
		return false
	}
	return bcrypt.CompareHashAndPassword([]byte(c.External.PasswordHash), []byte(pw)) == nil
}

// Holder keeps the live configuration and persists changes.
type Holder struct {
	mu      sync.RWMutex
	path    string
	dataDir string
	cfg     Config
	Fresh   bool // true when the file did not exist (first run)
}

// Load reads path, or creates the default configuration when it does not exist.
func Load(path, dataDir string) (*Holder, error) {
	h := &Holder{path: path, dataDir: dataDir}
	b, err := os.ReadFile(path)
	switch {
	case err == nil:
		if err := json.Unmarshal(b, &h.cfg); err != nil {
			return nil, fmt.Errorf("設定ファイル %s を読めません: %w", path, err)
		}
	case errors.Is(err, os.ErrNotExist):
		h.cfg = Default(dataDir)
		h.Fresh = true
	default:
		return nil, err
	}
	h.cfg.Normalize(dataDir)
	if h.Fresh {
		if err := h.saveLocked(); err != nil {
			return nil, err
		}
	}
	return h, nil
}

// Get returns a copy of the current configuration.
func (h *Holder) Get() Config {
	h.mu.RLock()
	defer h.mu.RUnlock()
	c := h.cfg
	c.Cameras = append([]Camera(nil), h.cfg.Cameras...)
	return c
}

// Set validates, stores and saves a new configuration.
func (h *Holder) Set(c Config) error {
	c.Normalize(h.dataDir)
	if err := c.Validate(); err != nil {
		return err
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	h.cfg = c
	h.Fresh = false
	return h.saveLocked()
}

func (h *Holder) saveLocked() error {
	if err := os.MkdirAll(filepath.Dir(h.path), 0o700); err != nil {
		return err
	}
	b, _ := json.MarshalIndent(h.cfg, "", "  ")
	tmp := h.path + ".tmp"
	if err := os.WriteFile(tmp, b, 0o600); err != nil {
		return err
	}
	return os.Rename(tmp, h.path)
}
