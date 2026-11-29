// Z4 Viewer: a viewer for several Z4 MotionCam cameras that also keeps an index, a read-ahead cache
// and (optionally) an archive of the recordings on this computer.
package main

import (
	"context"
	"flag"
	"fmt"
	"io"
	"log"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"runtime"
	"syscall"
	"time"

	"z4viewer/internal/config"
	"z4viewer/internal/server"
)

func defaultDataDir() string {
	if d, err := os.UserConfigDir(); err == nil {
		return filepath.Join(d, "Z4Viewer")
	}
	return "z4viewer-data"
}

func openBrowser(url string) {
	var cmd *exec.Cmd
	switch runtime.GOOS {
	case "windows":
		cmd = exec.Command("rundll32", "url.dll,FileProtocolHandler", url)
	case "darwin":
		cmd = exec.Command("open", url)
	default:
		cmd = exec.Command("xdg-open", url)
	}
	_ = cmd.Start()
}

func main() {
	dataDir := flag.String("data", defaultDataDir(), "設定・索引・保存データのフォルダ")
	cfgPath := flag.String("config", "", "設定ファイル（省略時は データフォルダの config.json）")
	noBrowser := flag.Bool("no-browser", false, "起動時にブラウザを開かない")
	flag.Parse()
	if err := os.MkdirAll(*dataDir, 0o700); err != nil {
		log.Fatalf("データフォルダを作れません: %v", err)
	}
	// log to the console and to a file (the file is what remains when the window is hidden)
	var out io.Writer = os.Stderr
	lp := filepath.Join(*dataDir, "viewer.log")
	if fi, err := os.Stat(lp); err == nil && fi.Size() > 5<<20 {
		_ = os.Remove(lp)
	}
	if f, err := os.OpenFile(lp, os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0o600); err == nil {
		defer f.Close()
		out = io.MultiWriter(os.Stderr, f)
	}
	log.SetOutput(out)
	log.SetFlags(log.LstdFlags)

	if *cfgPath == "" {
		*cfgPath = filepath.Join(*dataDir, "config.json")
	}
	h, err := config.Load(*cfgPath, *dataDir)
	if err != nil {
		log.Fatal(err)
	}
	srv, err := server.New(h, *dataDir, log.Printf)
	if err != nil {
		log.Fatal(err)
	}
	srv.Start()
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	c := h.Get()
	url := fmt.Sprintf("http://localhost:%d/", c.Port)
	log.Printf("Z4 Viewer を起動しました。ブラウザで %s を開いてください（設定: %s）", url, *cfgPath)
	if c.External.Enabled {
		log.Printf("外部公開: https://%s:%d/", c.External.Domain, c.External.Port)
	}
	if h.Fresh && !*noBrowser {
		go func() { time.Sleep(500 * time.Millisecond); openBrowser(url) }()
	}
	if err := srv.Run(ctx); err != nil {
		log.Printf("停止しました: %v", err)
		srv.Close()
		os.Exit(1)
	}
	srv.Close()
}
