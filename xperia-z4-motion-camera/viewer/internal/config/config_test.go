package config

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestLoadCreatesDefaultsAndSavesPrivate(t *testing.T) {
	dir := t.TempDir()
	p := filepath.Join(dir, "config.json")
	h, err := Load(p, dir)
	if err != nil {
		t.Fatal(err)
	}
	if !h.Fresh {
		t.Fatal("初回起動の印がありません")
	}
	c := h.Get()
	if c.Archive.Enabled || c.External.Enabled {
		t.Fatal("標準でアーカイブ・外部公開がオンです")
	}
	if c.SessionSecret == "" || c.Port != 8090 {
		t.Fatalf("既定値: %+v", c)
	}
	if fi, _ := os.Stat(p); fi.Mode().Perm() != 0o600 {
		t.Fatalf("設定ファイルの権限: %v", fi.Mode())
	}
	h2, _ := Load(p, dir)
	if h2.Fresh || h2.Get().SessionSecret != c.SessionSecret {
		t.Fatal("2回目の読み込み")
	}
}

func TestValidate(t *testing.T) {
	dir := t.TempDir()
	h, _ := Load(filepath.Join(dir, "c.json"), dir)
	good := h.Get()
	good.Cameras = []Camera{{Name: "玄関", Host: "192.168.10.21:8080"}}
	if err := h.Set(good); err != nil {
		t.Fatal(err)
	}
	if h.Get().Cameras[0].ID != "cam1" {
		t.Fatal("ID の自動採番")
	}
	cases := map[string]func(c *Config){
		"URL のホスト": func(c *Config) { c.Cameras[0].Host = "http://192.168.10.21/x" },
		"ポート":      func(c *Config) { c.Port = 70000 },
		"外部ポートが同じ": func(c *Config) {
			c.External = External{Enabled: true, Domain: "a.duckdns.org", Token: "t", Port: c.Port, PasswordHash: "x"}
		},
		"パスワードなし外部公開": func(c *Config) {
			c.External = External{Enabled: true, Domain: "a.duckdns.org", Token: "t", Port: 40443}
		},
		"ドメイン不正": func(c *Config) {
			c.External = External{Enabled: true, Domain: "bad domain", Token: "t", Port: 40443, PasswordHash: "x"}
		},
		"確認間隔": func(c *Config) { c.PollSeconds = 1 },
		"名前なし": func(c *Config) { c.Cameras[0].Name = " " },
	}
	for name, mut := range cases {
		c := h.Get()
		mut(&c)
		if err := c.Validate(); err == nil {
			t.Errorf("%s が通りました", name)
		}
	}
}

func TestPasswordIsHashed(t *testing.T) {
	var c Config
	if err := c.SetPassword("short"); err == nil {
		t.Fatal("短いパスワードが通りました")
	}
	if err := c.SetPassword("long enough pw"); err != nil {
		t.Fatal(err)
	}
	if strings.Contains(c.External.PasswordHash, "long enough") || !c.CheckPassword("long enough pw") || c.CheckPassword("nope") {
		t.Fatal("ハッシュの照合")
	}
}
