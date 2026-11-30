package camera

import (
	"context"
	"net"
	"testing"
	"time"
)

func TestValidNameAndStartTime(t *testing.T) {
	for _, n := range []string{"20261129_102640.mp4", "20261129_102640_2.mp4"} {
		if !ValidName(n) {
			t.Errorf("%s が無効", n)
		}
	}
	for _, n := range []string{"", "../20261129_102640.mp4", "20261129_102640.mp4/..", "20261129_102640.mp4\n", "a.mp4", "20261129_102640.mp4?x=1", "http://x/20261129_102640.mp4", "20261129_102640.MP4"} {
		if ValidName(n) {
			t.Errorf("%q が有効と判定されました", n)
		}
	}
	tm, ok := StartTime("20261129_102640_2.mp4", 540)
	if !ok || tm.UTC().Format("2006-01-02 15:04:05") != "2026-11-29 01:26:40" {
		t.Fatalf("日本時間の解釈: %v", tm.UTC())
	}
}

func TestPrivateAddresses(t *testing.T) {
	for ip, want := range map[string]bool{"192.168.10.5": true, "10.1.2.3": true, "172.16.0.1": true, "127.0.0.1": true, "::1": true, "fd00::1": true, "8.8.8.8": false, "203.0.113.4": false, "2001:db8::1": false} {
		if IsPrivateIP(net.ParseIP(ip)) != want {
			t.Errorf("%s -> %v", ip, !want)
		}
	}
}

func TestClientRefusesPublicAddress(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	if _, err := New("8.8.8.8:80").Status(ctx); err == nil {
		t.Fatal("公開アドレスへ接続しました")
	}
	if _, err := New("169.254.169.254:80").Status(ctx); err == nil {
		t.Fatal("リンクローカルへ接続しました")
	}
	if _, err := New("127.0.0.1:1").Rec(ctx, "../etc/passwd", ""); err == nil {
		t.Fatal("不正な録画名を受け付けました")
	}
}

func TestPinErrorMapping(t *testing.T) {
	for _, c := range []struct {
		status int
		body   string
		code   string
		out    int
	}{
		{401, `{"ok":false,"error":"pin_required"}`, "pin_required", 401},
		{401, `{"ok":false,"error":"pin_wrong"}`, "pin_wrong", 401},
		{429, `{"ok":false,"error":"pin_locked"}`, "pin_locked", 429},
		{429, ``, "pin_locked", 429},
		{401, `not json`, "pin_required", 401},
	} {
		e := pinError(c.status, []byte(c.body))
		if e.Code != c.code || e.Status != c.out {
			t.Errorf("%d %q -> %+v", c.status, c.body, e)
		}
	}
}
