package server

import (
	"bytes"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestIndexSurvivesRestartAndCameraDown(t *testing.T) {
	e := newEnv(t, envOpt{})
	now := time.Now()
	for i := 1; i <= 3; i++ {
		e.cams[0].Add(recName(now.Add(-time.Duration(i)*time.Hour), 0), bytes.Repeat([]byte{1}, 1000), 60000)
	}
	e.waitCount("cam1", 3)
	// the camera dies and the viewer is restarted: the timeline must still be drawn from the index
	e.cams[0].SetDown(true)
	e.restart()
	if got := len(e.timeline("cam1")["cam1"]); got != 3 {
		t.Fatalf("再起動後の索引: %d 件", got)
	}
	waitFor(t, "不通の表示", 5*time.Second, func() bool {
		var st struct {
			Cameras []struct{ Conn string } `json:"cameras"`
		}
		e.getJSON("/api/state", &st)
		return st.Cameras[0].Conn == "down"
	})
	if got := len(e.timeline("cam1")["cam1"]); got != 3 {
		t.Fatalf("不通中の索引: %d 件", got)
	}
	// and it reconnects by itself
	e.cams[0].SetDown(false)
	waitFor(t, "再接続", 8*time.Second, func() bool {
		var st struct {
			Cameras []struct {
				Conn   string
				LastOK int64
			} `json:"cameras"`
		}
		e.getJSON("/api/state", &st)
		return st.Cameras[0].Conn == "ok" && st.Cameras[0].LastOK > 0
	})
}

func TestTimelineFlagsAndUnknownDuration(t *testing.T) {
	e := newEnv(t, envOpt{})
	now := time.Now()
	e.cams[0].Add(recName(now.Add(-2*time.Hour), 0), []byte("a"), 90000)
	e.cams[0].Add(recName(now.Add(-time.Hour), 0), []byte("b"), -1)
	e.waitCount("cam1", 2)
	tl := e.timeline("cam1")["cam1"]
	if tl[0][1].(float64) != 90000 || tl[1][1].(float64) != -1 {
		t.Fatalf("長さ: %v", tl)
	}
	if int(tl[0][2].(float64))&flagOnCam == 0 {
		t.Fatal("カメラ上のフラグがありません")
	}
	// a 20 s window that only the 90 s recording overlaps
	var r tlResp
	st := now.Add(-2*time.Hour + 85*time.Second).UnixMilli()
	e.getJSON("/api/timeline?from="+itoa(st)+"&to="+itoa(st+20000)+"&cams=cam1", &r)
	if len(r.Cams["cam1"]) != 1 {
		t.Fatalf("範囲の重なり: %v", r.Cams)
	}
}

func TestPrefetchFetchesFromCameraOnce(t *testing.T) {
	e := newEnv(t, envOpt{})
	name := recName(time.Now().Add(-time.Hour), 0)
	data := bytes.Repeat([]byte("0123456789"), 5000)
	e.cams[0].Add(name, data, 60000)
	e.waitCount("cam1", 1)
	w := e.do("POST", "/api/prefetch", "", act, map[string]any{"cam": "cam1", "names": []string{name}})
	if w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	waitFor(t, "先読み完了", 3*time.Second, func() bool { return e.s.mgr.Has("cam1", name) })
	for i := 0; i < 4; i++ {
		w := e.do("GET", "/api/cam/cam1/rec/"+name, "", map[string]string{"Range": "bytes=100-199"}, nil)
		if w.Code != 206 || !bytes.Equal(w.Body.Bytes(), data[100:200]) {
			t.Fatalf("Range 応答: %d %d", w.Code, w.Body.Len())
		}
	}
	w = e.do("GET", "/api/cam/cam1/rec/"+name, "", nil, nil)
	if w.Code != 200 || !bytes.Equal(w.Body.Bytes(), data) {
		t.Fatal("全体の応答が違います")
	}
	if n := e.cams[0].Hits("/rec/" + name); n != 1 {
		t.Fatalf("カメラへの取得が %d 回（1回のはず）", n)
	}
	if n := e.s.mgr.CameraFetches("cam1"); n != 1 {
		t.Fatalf("取得回数 %d", n)
	}
}

func TestPlaybackStartsBeforeDownloadEnds(t *testing.T) {
	e := newEnv(t, envOpt{})
	name := recName(time.Now().Add(-time.Hour), 0)
	data := bytes.Repeat([]byte("abcdefghij"), 20000)
	e.cams[0].Add(name, data, 60000)
	e.waitCount("cam1", 1)
	// first request is not a prefetch: the cache fills while the reader follows it
	w := e.do("GET", "/api/cam/cam1/rec/"+name, "", map[string]string{"Range": "bytes=150000-"}, nil)
	if w.Code != 206 || !bytes.Equal(w.Body.Bytes(), data[150000:]) {
		t.Fatalf("途中からの応答: %d", w.Code)
	}
	if n := e.cams[0].Hits("/rec/" + name); n != 1 {
		t.Fatalf("カメラへの取得 %d 回", n)
	}
}

func TestInProgressRecordingIsProxiedNotCached(t *testing.T) {
	e := newEnv(t, envOpt{})
	name := recName(time.Now().Add(-10*time.Second), 0)
	e.cams[0].SetState("recording")
	e.cams[0].Add(name, bytes.Repeat([]byte("z"), 5000), -1)
	e.waitCount("cam1", 1)
	waitFor(t, "状態", 3*time.Second, func() bool { return e.s.cam("cam1").lastSt == "recording" })
	tl := e.timeline("cam1")["cam1"]
	if int(tl[0][2].(float64))&flagInProgress == 0 {
		t.Fatal("録画中のフラグがありません")
	}
	w := e.do("GET", "/api/cam/cam1/rec/"+name, "", map[string]string{"Range": "bytes=10-19"}, nil)
	if w.Code != 206 || w.Body.Len() != 10 {
		t.Fatalf("録画中の中継: %d", w.Code)
	}
	if e.s.mgr.Has("cam1", name) {
		t.Fatal("録画中のファイルがキャッシュされています")
	}
	// prefetch must refuse it too
	e.do("POST", "/api/prefetch", "", act, map[string]any{"cam": "cam1", "names": []string{name}})
	if e.s.mgr.Active("cam1") != 0 {
		t.Fatal("録画中のファイルを先読みしようとしました")
	}
}

func TestArchiveOffByDefault(t *testing.T) {
	e := newEnv(t, envOpt{})
	e.cams[0].Add(recName(time.Now().Add(-time.Hour), 0), []byte("x"), 1000)
	e.waitCount("cam1", 1)
	time.Sleep(1500 * time.Millisecond)
	if ents, _ := os.ReadDir(filepath.Join(e.dir, "archive")); len(ents) != 0 {
		t.Fatalf("標準でアーカイブが作られました: %v", ents)
	}
	if tl := e.timeline("cam1")["cam1"]; int(tl[0][2].(float64))&flagArchived != 0 {
		t.Fatal("保存済みになっています")
	}
}

func TestArchiveKeepsRecordingAfterCameraDeletesIt(t *testing.T) {
	mp4 := testMP4(t)
	e := newEnv(t, envOpt{archive: true})
	name := recName(time.Now().Add(-time.Hour), 0)
	e.cams[0].Add(name, mp4, -1) // camera does not know the length; the viewer reads it from the file
	e.waitCount("cam1", 1)
	waitFor(t, "アーカイブ", 8*time.Second, func() bool {
		tl := e.timeline("cam1")["cam1"]
		return len(tl) == 1 && int(tl[0][2].(float64))&flagArchived != 0
	})
	if _, err := os.Stat(filepath.Join(e.dir, "archive", "cam1", name)); err != nil {
		t.Fatal("保存ファイルがありません")
	}
	tl := e.timeline("cam1")["cam1"]
	if d := tl[0][1].(float64); d < 1500 || d > 2500 {
		t.Fatalf("ファイルから読んだ長さ: %v ms", d)
	}
	fetchesBefore := e.cams[0].Hits("/rec/")
	// the camera cleans up its oldest recording
	e.cams[0].Remove(name)
	waitFor(t, "カメラ上から消えた表示", 5*time.Second, func() bool {
		tl := e.timeline("cam1")["cam1"]
		return len(tl) == 1 && int(tl[0][2].(float64)) == flagArchived
	})
	w := e.do("GET", "/api/cam/cam1/rec/"+name, "", map[string]string{"Range": "bytes=0-1023"}, nil)
	if w.Code != 206 || !bytes.Equal(w.Body.Bytes(), mp4[:1024]) || w.Header().Get("Content-Type") != "video/mp4" {
		t.Fatalf("保存したファイルの再生: %d %s", w.Code, w.Header().Get("Content-Type"))
	}
	if e.cams[0].Hits("/rec/") != fetchesBefore {
		t.Fatal("保存済みの録画なのにカメラに取りに行きました")
	}
	// and the index (with the archive-only recording) survives a restart
	e.restart()
	if tl := e.timeline("cam1")["cam1"]; len(tl) != 1 || int(tl[0][2].(float64)) != flagArchived {
		t.Fatalf("再起動後: %v", tl)
	}
}

func TestArchiveSkipsRecordingBeingWritten(t *testing.T) {
	mp4 := testMP4(t)
	e := newEnv(t, envOpt{archive: true})
	e.cams[0].SetState("recording")
	old := recName(time.Now().Add(-time.Hour), 0)
	cur := recName(time.Now().Add(-5*time.Second), 0)
	e.cams[0].Add(old, mp4, 2000)
	e.cams[0].Add(cur, mp4, -1)
	waitFor(t, "古い方だけ保存", 8*time.Second, func() bool {
		_, err := os.Stat(filepath.Join(e.dir, "archive", "cam1", old))
		return err == nil
	})
	time.Sleep(1500 * time.Millisecond)
	if _, err := os.Stat(filepath.Join(e.dir, "archive", "cam1", cur)); err == nil {
		t.Fatal("書き込み中の録画を保存しました")
	}
	// when it is finished it is archived
	e.cams[0].SetState("watching")
	waitFor(t, "完了後に保存", 8*time.Second, func() bool {
		_, err := os.Stat(filepath.Join(e.dir, "archive", "cam1", cur))
		return err == nil
	})
}

func TestRetentionByDaysAndSize(t *testing.T) {
	mp4 := testMP4(t)
	e := newEnv(t, envOpt{archive: true, keep: 30})
	now := time.Now()
	n1 := recName(now.Add(-10*24*time.Hour), 0)
	n2 := recName(now.Add(-2*24*time.Hour), 0)
	n3 := recName(now.Add(-time.Hour), 0)
	for _, n := range []string{n1, n2, n3} {
		e.cams[0].Add(n, mp4, 2000)
	}
	waitFor(t, "3件保存", 10*time.Second, func() bool {
		tl := e.timeline("cam1")["cam1"]
		if len(tl) != 3 {
			return false
		}
		for _, r := range tl {
			if int(r[2].(float64))&flagArchived == 0 {
				return false
			}
		}
		return true
	})
	// shorten the keep period to 5 days: the 10-day-old one goes, the others stay
	c := e.cfg.Get()
	c.Archive.KeepDays, c.PollSeconds = 5, 5
	if err := e.cfg.Set(c); err != nil {
		t.Fatal(err)
	}
	e.s.retention()
	if _, err := os.Stat(filepath.Join(e.dir, "archive", "cam1", n1)); err == nil {
		t.Fatal("保存期間を過ぎた録画が残っています")
	}
	for _, n := range []string{n2, n3} {
		if _, err := os.Stat(filepath.Join(e.dir, "archive", "cam1", n)); err != nil {
			t.Fatalf("消えてはいけない録画が消えました: %s", n)
		}
	}
	// size limit: room for about one file only -> the oldest of the rest is removed first
	c = e.cfg.Get()
	c.Archive.MaxGB = float64(len(mp4)+len(mp4)/2) / 1e9
	c.PollSeconds = 5
	if err := e.cfg.Set(c); err != nil {
		t.Fatal(err)
	}
	e.s.retention()
	if _, err := os.Stat(filepath.Join(e.dir, "archive", "cam1", n2)); err == nil {
		t.Fatal("容量の上限を超えたのに古い録画が残っています")
	}
	if _, err := os.Stat(filepath.Join(e.dir, "archive", "cam1", n3)); err != nil {
		t.Fatal("新しい録画まで消えました")
	}
	// the camera still has the recording of n1 -> it must not be re-archived over and over
	time.Sleep(2500 * time.Millisecond)
	if _, err := os.Stat(filepath.Join(e.dir, "archive", "cam1", n1)); err == nil {
		t.Fatal("保存期間外の録画をまた保存しました")
	}
}

func TestBulkDeleteScopesAndProtection(t *testing.T) {
	mp4 := testMP4(t)
	e := newEnv(t, envOpt{cams: 2, archive: true})
	now := time.Now()
	e.cams[0].SetState("recording")
	names := []string{recName(now.Add(-3*time.Hour), 0), recName(now.Add(-2*time.Hour), 0), recName(now.Add(-10*time.Second), 0)}
	for _, n := range names {
		e.cams[0].Add(n, mp4, 2000)
	}
	other := recName(now.Add(-2*time.Hour), 0)
	e.cams[1].Add(other, mp4, 2000)
	e.waitCount("cam1", 3)
	e.waitCount("cam2", 1)
	waitFor(t, "保存", 10*time.Second, func() bool {
		a := e.timeline("cam1")["cam1"]
		b := e.timeline("cam2")["cam2"]
		return int(a[0][2].(float64))&flagArchived != 0 && int(a[1][2].(float64))&flagArchived != 0 && int(b[0][2].(float64))&flagArchived != 0
	})
	req := map[string]any{"from": now.Add(-4 * time.Hour).UnixMilli(), "to": now.UnixMilli(), "cams": []string{"cam1"}, "scope": "camera"}
	var sum bulkSummary
	preview := func(m map[string]any) bulkSummary {
		w := e.do("POST", "/api/bulk/preview", "", act, m)
		if w.Code != 200 {
			t.Fatal(w.Code, w.Body.String())
		}
		var s bulkSummary
		_ = jsonUnmarshal(w.Body.Bytes(), &s)
		return s
	}
	sum = preview(req)
	if sum.CamCount != 2 || sum.Protected != 1 || sum.PcCount != 0 || sum.CamBytes != int64(2*len(mp4)) {
		t.Fatalf("カメラ上の対象: %+v", sum)
	}
	// delete needs the confirmation token of an unchanged selection
	bad := map[string]any{"from": req["from"], "to": req["to"], "cams": req["cams"], "scope": "camera", "token": "1.abc"}
	if w := e.do("POST", "/api/bulk/delete", "", act, bad); w.Code != 409 {
		t.Fatalf("確認なしの削除が通りました: %d", w.Code)
	}
	if w := e.do("POST", "/api/bulk/delete", "", nil, map[string]any{"scope": "camera"}); w.Code != 403 {
		t.Fatalf("独自ヘッダなしの削除: %d", w.Code)
	}
	req["token"] = sum.Token
	w := e.do("POST", "/api/bulk/delete", "", act, req)
	if w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	got := e.cams[0].Names()
	if len(got) != 1 || got[0] != names[2] {
		t.Fatalf("カメラに残った録画: %v（録画中の1件だけのはず）", got)
	}
	if len(e.cams[1].Names()) != 1 {
		t.Fatal("選ばなかったカメラの録画が消えました")
	}
	// the PC copies are still there and still shown
	tl := e.timeline("cam1")["cam1"]
	if len(tl) != 3 || int(tl[0][2].(float64)) != flagArchived || int(tl[1][2].(float64)) != flagArchived {
		t.Fatalf("カメラ削除後の表示: %v", tl)
	}
	// now PC only
	req = map[string]any{"from": now.Add(-4 * time.Hour).UnixMilli(), "to": now.UnixMilli(), "cams": []string{"cam1"}, "scope": "pc"}
	sum = preview(req)
	if sum.PcCount < 2 || sum.CamCount != 0 {
		t.Fatalf("パソコン上の対象: %+v", sum)
	}
	req["token"] = sum.Token
	if w := e.do("POST", "/api/bulk/delete", "", act, req); w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	if _, err := os.Stat(filepath.Join(e.dir, "archive", "cam1", names[0])); err == nil {
		t.Fatal("パソコン上のファイルが残っています")
	}
	if tl := e.timeline("cam1")["cam1"]; len(tl) != 1 {
		t.Fatalf("両方消えた録画が索引に残っています: %v", tl)
	}
	// both: cam2 has its recording on camera and on the PC
	req = map[string]any{"from": now.Add(-4 * time.Hour).UnixMilli(), "to": now.UnixMilli(), "cams": []string{"cam2"}, "scope": "both"}
	sum = preview(req)
	if sum.Count != 1 || sum.CamCount != 1 || sum.PcCount != 1 {
		t.Fatalf("両方の対象: %+v", sum)
	}
	req["token"] = sum.Token
	if w := e.do("POST", "/api/bulk/delete", "", act, req); w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	if len(e.cams[1].Names()) != 0 {
		t.Fatal("カメラ側が消えていません")
	}
	if _, err := os.Stat(filepath.Join(e.dir, "archive", "cam2", other)); err == nil {
		t.Fatal("パソコン側が消えていません")
	}
	// a changed selection invalidates an old token
	sum2 := preview(map[string]any{"from": now.Add(-4 * time.Hour).UnixMilli(), "to": now.UnixMilli(), "cams": []string{"cam1"}, "scope": "camera"})
	e.cams[0].Add(recName(now.Add(-90*time.Minute), 0), mp4, 2000)
	e.waitCount("cam1", 2)
	r := map[string]any{"from": now.Add(-4 * time.Hour).UnixMilli(), "to": now.UnixMilli(), "cams": []string{"cam1"}, "scope": "camera", "token": sum2.Token}
	if w := e.do("POST", "/api/bulk/delete", "", act, r); w.Code != 409 {
		t.Fatalf("状況が変わったのに通りました: %d", w.Code)
	}
}

func TestAuthExternalNeedsPasswordAndBlocks(t *testing.T) {
	e := newEnv(t, envOpt{extPw: "correct horse"})
	tlsH := e.s.Handler(true)
	ext := "203.0.113.9:4000"
	if w := e.doWith(tlsH, "GET", "/api/state", ext, nil, nil); w.Code != 401 {
		t.Fatalf("外部からパスワードなしで通りました: %d", w.Code)
	}
	if w := e.doWith(tlsH, "GET", "/", ext, nil, nil); w.Code != 200 {
		t.Fatalf("画面そのものは出る: %d", w.Code)
	}
	if w := e.doWith(e.h, "GET", "/api/state", ext, nil, nil); w.Code != 403 {
		t.Fatalf("外部からの HTTP が通りました: %d", w.Code)
	}
	if w := e.do("GET", "/api/state", "", nil, nil); w.Code != 200 {
		t.Fatalf("LAN からパスワードなしで見られない: %d", w.Code)
	}
	if w := e.do("GET", "/api/state", "[::1]:1234", nil, nil); w.Code != 200 {
		t.Fatalf("ループバック: %d", w.Code)
	}
	// forged forwarding headers do not turn an outside client into a LAN client
	if w := e.doWith(tlsH, "GET", "/api/state", ext, map[string]string{"X-Forwarded-For": "192.168.10.5", "X-Real-IP": "192.168.10.5"}, nil); w.Code != 401 {
		t.Fatal("転送ヘッダを信用しています")
	}
	// login without the CSRF header is refused, with the header and a wrong password: 401
	if w := e.doWith(tlsH, "POST", "/api/login", ext, nil, map[string]string{"password": "x"}); w.Code != 403 {
		t.Fatalf("独自ヘッダなしのログイン: %d", w.Code)
	}
	for i := 1; i <= 4; i++ {
		if w := e.doWith(tlsH, "POST", "/api/login", ext, act, map[string]string{"password": "wrong"}); w.Code != 401 {
			t.Fatalf("%d 回目の失敗: %d", i, w.Code)
		}
	}
	if w := e.doWith(tlsH, "POST", "/api/login", ext, act, map[string]string{"password": "wrong"}); w.Code != 429 {
		t.Fatalf("5回目でブロックされない: %d", w.Code)
	}
	// blocked even with the right password, from that address only
	if w := e.doWith(tlsH, "POST", "/api/login", ext, act, map[string]string{"password": "correct horse"}); w.Code != 429 {
		t.Fatalf("ブロック中に通りました: %d", w.Code)
	}
	if w := e.doWith(tlsH, "POST", "/api/login", "203.0.113.10:1", act, map[string]string{"password": "correct horse"}); w.Code != 200 {
		t.Fatalf("別のアドレスまでブロックされた: %d", w.Code)
	}
	// after 15 minutes the block ends
	now := time.Now()
	e.s.lim.now = func() time.Time { return now.Add(16 * time.Minute) }
	w := e.doWith(tlsH, "POST", "/api/login", ext, act, map[string]string{"password": "correct horse"})
	if w.Code != 200 {
		t.Fatalf("15分後に解除されない: %d", w.Code)
	}
	cookie := w.Header().Get("Set-Cookie")
	if !strings.Contains(cookie, "HttpOnly") || !strings.Contains(cookie, "Secure") || !strings.Contains(cookie, "SameSite=Strict") {
		t.Fatalf("Cookie の属性: %s", cookie)
	}
	ck := strings.SplitN(cookie, ";", 2)[0]
	if w := e.doWith(tlsH, "GET", "/api/state", ext, map[string]string{"Cookie": ck}, nil); w.Code != 200 {
		t.Fatalf("ログイン後: %d", w.Code)
	}
	// settings are LAN-only even with a valid session
	if w := e.doWith(tlsH, "GET", "/api/settings", ext, map[string]string{"Cookie": ck}, nil); w.Code != 403 {
		t.Fatalf("外部から設定が見られます: %d", w.Code)
	}
	// a foreign Origin is refused
	hd := map[string]string{"Cookie": ck, "X-Z4-Action": "1", "Origin": "https://evil.example"}
	if w := e.doWith(tlsH, "POST", "/api/prefetch", ext, hd, map[string]any{"cam": "cam1"}); w.Code != 403 {
		t.Fatalf("他サイトの Origin: %d", w.Code)
	}
	// the password is stored only as a hash
	b, _ := os.ReadFile(filepath.Join(e.dir, "config.json"))
	if strings.Contains(string(b), "correct horse") || !strings.Contains(string(b), "$2a$") {
		t.Fatal("パスワードが平文で保存されています")
	}
}

func TestBasicAuthFailuresAlsoBlock(t *testing.T) {
	e := newEnv(t, envOpt{extPw: "correct horse"})
	tlsH := e.s.Handler(true)
	ext := "198.51.100.7:1"
	bad := map[string]string{"Authorization": "Basic " + b64("u:nope")}
	for i := 0; i < 5; i++ {
		e.doWith(tlsH, "GET", "/api/state", ext, bad, nil)
	}
	good := map[string]string{"Authorization": "Basic " + b64("u:correct horse")}
	if w := e.doWith(tlsH, "GET", "/api/state", ext, good, nil); w.Code != 429 {
		t.Fatalf("Basic 認証の失敗がブロックにつながらない: %d", w.Code)
	}
}

func TestLANPasswordOption(t *testing.T) {
	e := newEnv(t, envOpt{extPw: "correct horse", lanPw: true})
	if w := e.do("GET", "/api/state", "", nil, nil); w.Code != 401 {
		t.Fatalf("LAN でもパスワードを求める設定: %d", w.Code)
	}
	if w := e.do("POST", "/api/login", "", act, map[string]string{"password": "correct horse"}); w.Code != 200 {
		t.Fatalf("LAN ログイン: %d", w.Code)
	}
}

func TestRelayAllowlistAndSSRF(t *testing.T) {
	e := newEnv(t, envOpt{})
	for _, p := range []string{
		"/api/cam/cam1/rec/..%2f..%2fetc%2fpasswd", "/api/cam/cam1/rec/x.mp4", "/api/cam/cam1/rec/20260101_000000.mp4%0d%0aX:1",
		"/api/cam/cam1/rec/http:%2f%2f169.254.169.254%2fa.mp4", "/api/cam/..%2fcam1/live", "/api/cam/nope/live",
	} {
		w := e.do("GET", p, "", nil, nil)
		if w.Code != 400 && w.Code != 404 {
			t.Errorf("%s -> %d", p, w.Code)
		}
	}
	if w := e.do("GET", "/api/cam/cam1/anything", "", nil, nil); w.Code != 404 {
		t.Fatalf("許可していない経路: %d", w.Code)
	}
	// camera addresses outside the LAN are refused at connection time
	w := e.do("POST", "/api/settings/test-camera", "", act, map[string]string{"host": "8.8.8.8:8080"})
	if !strings.Contains(w.Body.String(), `"ok":false`) {
		t.Fatalf("公開アドレスのカメラ: %s", w.Body.String())
	}
	if w := e.do("POST", "/api/settings/test-camera", "", act, map[string]string{"host": "http://169.254.169.254/x"}); w.Code != 400 {
		t.Fatalf("URL 形式のアドレス: %d", w.Code)
	}
}

func TestSettingsSaveMasksSecretsAndApplies(t *testing.T) {
	e := newEnv(t, envOpt{})
	in := map[string]any{"port": 8090, "pollSeconds": 10, "cameraUtcOffsetMinutes": 540, "lanPassword": false,
		"cameras":  []map[string]any{{"id": "cam1", "name": "玄関", "host": strings.TrimPrefix(e.srvs[0].URL, "http://")}, {"name": "庭", "host": "192.168.10.22:8080"}},
		"external": map[string]any{"enabled": true, "domain": "Example.duckdns.org", "token": "tok-secret-1", "port": 40443, "newPassword": "longpassword1"},
		"archive":  map[string]any{"enabled": false, "keepDays": 14, "maxGB": 20}, "cache": map[string]any{"maxMB": 256}}
	w := e.do("POST", "/api/settings", "", act, in)
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"restartNeeded":true`) {
		t.Fatalf("設定の保存: %d %s", w.Code, w.Body.String())
	}
	w = e.do("GET", "/api/settings", "", nil, nil)
	if strings.Contains(w.Body.String(), "tok-secret-1") || strings.Contains(w.Body.String(), "$2a$") {
		t.Fatal("設定画面にトークンやハッシュが出ています")
	}
	if !strings.Contains(w.Body.String(), `"tokenSet":true`) || !strings.Contains(w.Body.String(), `"cam2"`) {
		t.Fatalf("設定の内容: %s", w.Body.String())
	}
	// saving again without a token keeps the saved one
	in["external"].(map[string]any)["token"] = ""
	in["external"].(map[string]any)["newPassword"] = ""
	if w := e.do("POST", "/api/settings", "", act, in); w.Code != 200 {
		t.Fatalf("2回目: %d %s", w.Code, w.Body.String())
	}
	if e.cfg.Get().External.Token != "tok-secret-1" {
		t.Fatal("トークンが消えました")
	}
	if len(e.s.camList()) != 2 {
		t.Fatal("カメラの追加が反映されません")
	}
	// invalid values are refused
	in["external"].(map[string]any)["port"] = 8090
	if w := e.do("POST", "/api/settings", "", act, in); w.Code != 400 {
		t.Fatalf("同じポートが通りました: %d", w.Code)
	}
}

func TestLiveSharedUpstreamAndReconnect(t *testing.T) {
	e := newEnv(t, envOpt{})
	ts := httptest.NewServer(e.h)
	defer ts.Close()
	open := func() (*http.Response, context_cancel) {
		ctx, cancel := ctxCancel()
		req, _ := http.NewRequestWithContext(ctx, "GET", ts.URL+"/api/cam/cam1/live", nil)
		resp, err := http.DefaultClient.Do(req)
		if err != nil || resp.StatusCode != 200 {
			t.Fatalf("ライブ接続: %v", err)
		}
		return resp, cancel
	}
	readFrame := func(resp *http.Response) {
		buf := make([]byte, 4096)
		if _, err := io.ReadFull(resp.Body, buf); err != nil {
			t.Fatalf("映像を読めません: %v", err)
		}
	}
	r1, c1 := open()
	r2, c2 := open()
	readFrame(r1)
	readFrame(r2)
	if n := e.cams[0].OpenStreams(); n != 1 {
		t.Fatalf("カメラへのストリームが %d 本（2人が見ても1本のはず）", n)
	}
	// camera drops: viewers stay connected and frames resume after it returns
	e.cams[0].SetDown(true)
	time.Sleep(1200 * time.Millisecond)
	e.cams[0].SetDown(false)
	waitFor(t, "ストリーム再接続", 8*time.Second, func() bool { return e.cams[0].OpenStreams() == 1 })
	readFrame(r1)
	// viewers leave -> the camera is released
	c1()
	c2()
	r1.Body.Close()
	r2.Body.Close()
	waitFor(t, "切断の伝播", 5*time.Second, func() bool { return e.cams[0].OpenStreams() == 0 })
}

func TestLiveViewerLimit(t *testing.T) {
	e := newEnv(t, envOpt{})
	ts := httptest.NewServer(e.h)
	defer ts.Close()
	var cancels []context_cancel
	defer func() {
		for _, c := range cancels {
			c()
		}
	}()
	codes := []int{}
	for i := 0; i < 8; i++ {
		ctx, cancel := ctxCancel()
		cancels = append(cancels, cancel)
		req, _ := http.NewRequestWithContext(ctx, "GET", ts.URL+"/api/cam/cam1/live", nil)
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		codes = append(codes, resp.StatusCode)
	}
	ok, busy := 0, 0
	for _, c := range codes {
		if c == 200 {
			ok++
		} else if c == 429 {
			busy++
		}
	}
	if ok != 6 || busy != 2 {
		t.Fatalf("同時視聴の上限: %v", codes)
	}
}

func TestMonitoringToggleRelayed(t *testing.T) {
	e := newEnv(t, envOpt{})
	if w := e.do("POST", "/api/cam/cam1/monitoring", "", act, map[string]bool{"on": false}); w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	if e.cams[0].Monitoring() {
		t.Fatal("監視がオフになっていません")
	}
	if w := e.do("POST", "/api/cam/cam1/monitoring", "", nil, map[string]bool{"on": true}); w.Code != 403 {
		t.Fatalf("独自ヘッダなし: %d", w.Code)
	}
}

func TestMonitoringNeedsTheCamerasKioskPin(t *testing.T) {
	e := newEnv(t, envOpt{})
	e.cams[0].SetPin("4321")
	type answer struct {
		OK    bool   `json:"ok"`
		Error string `json:"error"`
	}
	code := func(body map[string]any) (int, answer) {
		w := e.do("POST", "/api/cam/cam1/monitoring", "", act, body)
		var a answer
		_ = json.Unmarshal(w.Body.Bytes(), &a)
		return w.Code, a
	}
	if c, a := code(map[string]any{"on": false}); c != 401 || a.Error != "pin_required" {
		t.Fatalf("PINなし: %d %+v", c, a)
	}
	if !e.cams[0].Monitoring() {
		t.Fatal("PINなしで監視が切れました")
	}
	if c, a := code(map[string]any{"on": false, "pin": "0000"}); c != 401 || a.Error != "pin_wrong" {
		t.Fatalf("違うPIN: %d %+v", c, a)
	}
	if c, a := code(map[string]any{"on": false, "pin": "4321"}); c != 200 || !a.OK {
		t.Fatalf("正しいPIN: %d %+v", c, a)
	}
	if e.cams[0].Monitoring() {
		t.Fatal("正しいPINで監視が切れません")
	}
	// five wrong tries lock the camera for 15 minutes: the camera's 429 is passed on, even for the right PIN
	for i := 0; i < 5; i++ {
		code(map[string]any{"on": true, "pin": "9999"})
	}
	if c, a := code(map[string]any{"on": true, "pin": "4321"}); c != 429 || a.Error != "pin_locked" {
		t.Fatalf("ロック: %d %+v", c, a)
	}
	if e.cams[0].Monitoring() {
		t.Fatal("ロック中に監視が入りました")
	}
	// the PIN is neither kept nor put in the config or the index
	_ = filepath.Walk(e.dir, func(p string, info os.FileInfo, err error) error {
		if err == nil && !info.IsDir() {
			if b, _ := os.ReadFile(p); strings.Contains(string(b), "4321") {
				t.Errorf("%s にPINが残っています", p)
			}
		}
		return nil
	})
}

func TestMonitoringWithoutKioskNeedsNoPin(t *testing.T) {
	e := newEnv(t, envOpt{})
	if w := e.do("POST", "/api/cam/cam1/monitoring", "", act, map[string]any{"on": false, "pin": "ignored"}); w.Code != 200 {
		t.Fatal(w.Code)
	}
}

func TestHostHeaderRebindingRefused(t *testing.T) {
	e := newEnv(t, envOpt{})
	for host, want := range map[string]int{
		"192.168.10.2:8765": 200, "localhost:8765": 200, "mypc:8765": 200, "pc.local": 200, "[::1]:8765": 200,
		"evil.example.com": 400, "evil.example.com:8765": 400, "192.168.10.2.evil.example": 400,
	} {
		w := e.do("GET", "/api/state", "", map[string]string{"Host": host}, nil)
		if w.Code != want {
			t.Errorf("Host %s: %d (期待 %d)", host, w.Code, want)
		}
	}
}

func TestRelayAllowlistMethodsAndPaths(t *testing.T) {
	e := newEnv(t, envOpt{})
	cases := []struct {
		method, path string
		want         int
	}{
		{"POST", "/api/cam/cam1/rec/20260101_000000.mp4", 405}, // read-only route
		{"GET", "/api/cam/cam1/delete", 404},                   // camera delete is never relayed
		{"POST", "/api/cam/cam1/api/delete", 404},
		{"GET", "/api/cam/cam1/api/settings", 404},
		{"GET", "/api/cam/cam1/rec/20260101_000000.mp4/../../x", 404},
		{"GET", "/api/cam/cam1/rec/20260101_000000.MP4", 400},
		{"GET", "/api/cam/cam1/rec/20260101_000000.mp4%00", 400},
		{"GET", "/api/cam/cam1/thumb/..%2f..%2fapi%2fdelete", 400},
		{"GET", "/api/cam/cam1/live/extra", 404},
	}
	for _, c := range cases {
		hd := map[string]string{}
		if c.method == "POST" {
			hd = act
		}
		w := e.do(c.method, c.path, "", hd, nil)
		if w.Code != c.want && !(c.want == 404 && (w.Code == 301 || w.Code == 405)) {
			t.Errorf("%s %s -> %d (期待 %d)", c.method, c.path, w.Code, c.want)
		}
	}
	// monitoring accepts only a JSON boolean and needs the custom header
	if w := e.do("POST", "/api/cam/cam1/monitoring", "", nil, map[string]any{"on": true}); w.Code != 403 {
		t.Errorf("ヘッダなしの監視切替: %d", w.Code)
	}
	if w := e.do("POST", "/api/cam/cam1/monitoring", "", act, map[string]any{"on": "maybe"}); w.Code != 400 {
		t.Errorf("不正な値の監視切替: %d", w.Code)
	}
	if w := e.do("GET", "/api/cam/cam1/monitoring", "", nil, nil); w.Code != 405 && w.Code != 404 {
		t.Errorf("GET の監視切替: %d", w.Code)
	}
}

func TestExternalSettingsAndBulkNeedLoginAndOrigin(t *testing.T) {
	e := newEnv(t, envOpt{extPw: "correct horse"})
	tlsH := e.s.Handler(true)
	ext := "203.0.113.9:4000"
	for _, p := range []string{"/api/bulk/preview", "/api/bulk/delete", "/api/settings", "/api/prefetch"} {
		if w := e.doWith(tlsH, "POST", p, ext, act, map[string]any{}); w.Code != 401 && w.Code != 403 {
			t.Errorf("未ログインの外部から %s: %d", p, w.Code)
		}
	}
	// the external Host must be our own domain once one is configured
	w := e.doWith(tlsH, "GET", "/", ext, map[string]string{"Host": "attacker.example.net"}, nil)
	if w.Code != 400 {
		t.Errorf("他のドメイン名での接続: %d", w.Code)
	}
}
