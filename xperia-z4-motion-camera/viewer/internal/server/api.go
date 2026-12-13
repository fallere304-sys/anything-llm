package server

import (
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"sort"
	"strconv"
	"strings"
	"time"

	"z4viewer/internal/camera"
	"z4viewer/internal/config"
	"z4viewer/internal/media"
	"z4viewer/internal/store"
)

// flag bits of a timeline entry
const (
	flagOnCam      = 1
	flagArchived   = 2
	flagInProgress = 4
)

func (s *Server) handleState(w http.ResponseWriter, r *http.Request) {
	cfg := s.cfg.Get()
	type camOut struct {
		ID      string         `json:"id"`
		Name    string         `json:"name"`
		Conn    string         `json:"conn"`
		LastOK  int64          `json:"lastOk"`
		Err     string         `json:"error,omitempty"`
		Status  map[string]any `json:"status"`
		Viewers int            `json:"viewers"`
		Live    bool           `json:"liveConnected"`
		Recs    int            `json:"recs"`
	}
	cams := []camOut{}
	for _, cs := range s.camList() {
		cs.mu.Lock()
		o := camOut{ID: cs.cam.ID, Name: cs.cam.Name, Conn: cs.conn, Err: cs.lastErr, Recs: cs.recCount}
		if !cs.lastOK.IsZero() {
			o.LastOK = cs.lastOK.UnixMilli()
		}
		o.Status = pick(cs.status, "state", "battery", "tempC", "monitoring", "rotation", "mode", "time", "lastStop")
		cs.mu.Unlock()
		o.Viewers, o.Live, _, _ = cs.hub.Info()
		cams = append(cams, o)
	}
	total, onCam, archived, archBytes, _ := s.st.Counts()
	cn, cb := s.mgr.Stats()
	out := map[string]any{
		"now": time.Now().UnixMilli(), "version": s.st.Version(), "cameras": cams,
		"lan":         isLAN(clientIP(r)),
		"firstRun":    len(cfg.Cameras) == 0,
		"archive":     map[string]any{"enabled": cfg.Archive.Enabled, "count": archived, "bytes": archBytes, "keepDays": cfg.Archive.KeepDays, "maxGB": cfg.Archive.MaxGB},
		"cache":       map[string]any{"count": cn, "bytes": cb, "maxMB": cfg.Cache.MaxMB},
		"indexed":     map[string]any{"total": total, "onCamera": onCam},
		"external":    map[string]any{"enabled": cfg.External.Enabled, "domain": cfg.External.Domain, "port": cfg.External.Port},
		"needsLogin":  false,
		"camOffset":   cfg.CameraUTCOffset,
		"maxViewers":  media.MaxViewers,
		"lanPassword": cfg.LANPassword,
	}
	if s.certM != nil && isLAN(clientIP(r)) {
		out["cert"] = s.certM.Status()
	}
	writeJSON(w, 200, out)
}

func pick(m map[string]any, keys ...string) map[string]any {
	out := map[string]any{}
	for _, k := range keys {
		if v, ok := m[k]; ok {
			out[k] = v
		}
	}
	return out
}

func (s *Server) camIDs(q string) []string {
	var ids []string
	for _, id := range strings.Split(q, ",") {
		if id = strings.TrimSpace(id); id != "" && s.cam(id) != nil {
			ids = append(ids, id)
		}
	}
	if len(ids) == 0 {
		for _, cs := range s.camList() {
			ids = append(ids, cs.cam.ID)
		}
	}
	return ids
}

func (s *Server) handleTimeline(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query()
	from, e1 := strconv.ParseInt(q.Get("from"), 10, 64)
	to, e2 := strconv.ParseInt(q.Get("to"), 10, 64)
	if e1 != nil || e2 != nil || to <= from || to-from > 400*24*3600*1000 {
		httpErr(w, 400, "期間が正しくありません")
		return
	}
	ids := s.camIDs(q.Get("cams"))
	recs, err := s.st.Range(ids, from, to)
	if err != nil {
		httpErr(w, 500, "索引を読めません")
		return
	}
	if len(recs) > 50000 {
		recs = recs[:50000]
	}
	newest := map[string]string{}
	for _, id := range ids {
		if cs := s.cam(id); cs != nil {
			cs.mu.Lock()
			rec := cs.lastSt == "recording"
			cs.mu.Unlock()
			if rec {
				if n, ok, _ := s.st.Newest(id); ok {
					newest[id] = n.Name
				}
			}
		}
	}
	out := map[string][][]any{}
	for _, id := range ids {
		out[id] = [][]any{}
	}
	for _, rc := range recs {
		fl := 0
		if rc.OnCam {
			fl |= flagOnCam
		}
		if rc.Archived {
			fl |= flagArchived
		}
		if newest[rc.Cam] == rc.Name {
			fl |= flagInProgress
		}
		out[rc.Cam] = append(out[rc.Cam], []any{rc.Start, rc.Dur, fl, rc.Name, rc.Size})
	}
	writeJSON(w, 200, map[string]any{"version": s.st.Version(), "now": time.Now().UnixMilli(), "cams": out})
}

func (s *Server) camAndName(w http.ResponseWriter, r *http.Request) (*camState, string, bool) {
	cs := s.cam(r.PathValue("id"))
	if cs == nil {
		httpErr(w, 404, "カメラが見つかりません")
		return nil, "", false
	}
	name := r.PathValue("name")
	if name != "" && !camera.ValidName(name) {
		httpErr(w, 400, "録画名が正しくありません")
		return nil, "", false
	}
	return cs, name, true
}

// handleRec serves one recording: the archive copy if there is one, else the cache (filled from
// the camera at most once), else - for the recording still being written - straight from the camera.
func (s *Server) handleRec(w http.ResponseWriter, r *http.Request) {
	cs, name, ok := s.camAndName(w, r)
	if !ok {
		return
	}
	id := cs.cam.ID
	rec, known, _ := s.st.Get(id, name)
	if known && rec.Archived {
		if f, err := os.Open(s.archivePath(id, name)); err == nil {
			defer f.Close()
			fi, _ := f.Stat()
			var head [512]byte
			n, _ := f.ReadAt(head[:], 0)
			w.Header().Set("Content-Type", sniffType(head[:n]))
			w.Header().Set("Cache-Control", "private, max-age=3600")
			http.ServeContent(w, r, "", fi.ModTime(), f)
			return
		}
	}
	if known && s.protected(id, rec) {
		s.proxyRec(w, r, cs, name)
		return
	}
	if known && !rec.OnCam && !rec.Archived {
		httpErr(w, 404, "録画が見つかりません")
		return
	}
	e := s.mgr.Ensure(id, name, false)
	if err := e.Serve(w, r); err != nil {
		if errors.Is(err, http.ErrAbortHandler) {
			panic(http.ErrAbortHandler)
		}
		if r.Context().Err() == nil {
			httpErr(w, 502, "カメラから録画を取得できません")
		}
	}
}

func sniffType(b []byte) string {
	if len(b) >= 4 && b[0] == 0x1A && b[1] == 0x45 && b[2] == 0xDF && b[3] == 0xA3 {
		return "video/webm"
	}
	if len(b) >= 12 && string(b[4:8]) == "ftyp" {
		return "video/mp4"
	}
	return "application/octet-stream"
}

// proxyRec relays a Range request without caching (the file is still growing).
func (s *Server) proxyRec(w http.ResponseWriter, r *http.Request, cs *camState, name string) {
	resp, err := cs.client.Rec(r.Context(), name, r.Header.Get("Range"))
	if err != nil {
		httpErr(w, 502, "カメラに接続できません")
		return
	}
	defer resp.Body.Close()
	for _, h := range []string{"Content-Type", "Content-Length", "Content-Range", "Accept-Ranges"} {
		if v := resp.Header.Get(h); v != "" {
			w.Header().Set(h, v)
		}
	}
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(resp.StatusCode)
	_, _ = io.Copy(w, resp.Body)
}

func (s *Server) handleThumb(w http.ResponseWriter, r *http.Request) {
	cs, name, ok := s.camAndName(w, r)
	if !ok {
		return
	}
	if b, err := os.ReadFile(s.archivePath(cs.cam.ID, name) + ".jpg"); err == nil {
		w.Header().Set("Content-Type", "image/jpeg")
		w.Header().Set("Cache-Control", "private, max-age=86400")
		w.Write(b)
		return
	}
	resp, err := cs.client.Thumb(r.Context(), name)
	if err != nil || resp.StatusCode != 200 {
		if resp != nil {
			resp.Body.Close()
		}
		httpErr(w, 404, "サムネイルがありません")
		return
	}
	defer resp.Body.Close()
	w.Header().Set("Content-Type", "image/jpeg")
	w.Header().Set("Cache-Control", "private, max-age=86400")
	_, _ = io.Copy(w, io.LimitReader(resp.Body, 1<<20))
}

func (s *Server) handleSnapshot(w http.ResponseWriter, r *http.Request) {
	cs, _, ok := s.camAndName(w, r)
	if !ok {
		return
	}
	resp, err := cs.client.Snapshot(r.Context())
	if err != nil || resp.StatusCode != 200 {
		if resp != nil {
			resp.Body.Close()
		}
		httpErr(w, 502, "カメラに接続できません")
		return
	}
	defer resp.Body.Close()
	w.Header().Set("Content-Type", "image/jpeg")
	w.Header().Set("Cache-Control", "no-store")
	_, _ = io.Copy(w, io.LimitReader(resp.Body, 8<<20))
}

func (s *Server) handleLive(w http.ResponseWriter, r *http.Request) {
	cs, _, ok := s.camAndName(w, r)
	if !ok {
		return
	}
	if err := cs.hub.Serve(w, r); err != nil {
		if errors.Is(err, media.ErrTooMany) {
			httpErr(w, 429, "同時に見られる数の上限です")
			return
		}
		httpErr(w, 502, "映像を開始できません")
	}
}

func (s *Server) handleMonitoring(w http.ResponseWriter, r *http.Request) {
	cs, _, ok := s.camAndName(w, r)
	if !ok {
		return
	}
	var body struct {
		On  bool
		Pin string // the kiosk PIN of the camera, passed through once; never stored, logged or put in a URL
	}
	if !readJSON(w, r, &body) {
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 15*time.Second)
	defer cancel()
	if err := cs.client.SetMonitoring(ctx, body.On, body.Pin); err != nil {
		var pe *camera.PinError
		if errors.As(err, &pe) { // the camera's reason is shown as it is: pin_required / pin_wrong / pin_locked
			writeJSON(w, pe.Status, map[string]any{"ok": false, "error": pe.Code})
			return
		}
		httpErr(w, 502, "カメラに伝えられませんでした")
		return
	}
	s.kickPoll(cs)
	writeJSON(w, 200, map[string]any{"ok": true})
}

// handlePrefetch starts the read-ahead of the next recordings (the screen sends what it will need).
func (s *Server) handlePrefetch(w http.ResponseWriter, r *http.Request) {
	var body struct {
		Cam   string   `json:"cam"`
		Names []string `json:"names"`
	}
	if !readJSON(w, r, &body) {
		return
	}
	cs := s.cam(body.Cam)
	if cs == nil || len(body.Names) > 6 {
		httpErr(w, 400, "指定が正しくありません")
		return
	}
	queued, ready := 0, 0
	for _, n := range body.Names {
		rec, ok, _ := s.st.Get(cs.cam.ID, n)
		if !camera.ValidName(n) || !ok || rec.Archived || !rec.OnCam || s.protected(cs.cam.ID, rec) {
			continue
		}
		if s.mgr.Has(cs.cam.ID, n) {
			ready++
			continue
		}
		s.mgr.Ensure(cs.cam.ID, n, true)
		queued++
	}
	writeJSON(w, 200, map[string]any{"queued": queued, "ready": ready})
}

// ---- bulk delete ----

type bulkReq struct {
	From  int64    `json:"from"`
	To    int64    `json:"to"`
	Cams  []string `json:"cams"`
	Scope string   `json:"scope"` // camera | pc | both
	Token string   `json:"token"`
}

type bulkSummary struct {
	Count     int    `json:"count"`
	CamCount  int    `json:"camCount"`
	CamBytes  int64  `json:"camBytes"`
	PcCount   int    `json:"pcCount"`
	PcBytes   int64  `json:"pcBytes"`
	Protected int    `json:"protected"`
	Token     string `json:"token,omitempty"`
}

func (s *Server) bulkSelect(q bulkReq) ([]store.Rec, bulkSummary, error) {
	if q.To <= q.From {
		return nil, bulkSummary{}, errors.New("期間が正しくありません")
	}
	if q.Scope != "camera" && q.Scope != "pc" && q.Scope != "both" {
		return nil, bulkSummary{}, errors.New("削除の対象（カメラ上／パソコン上／両方）を選んでください")
	}
	var ids []string
	for _, c := range q.Cams {
		if s.cam(c) != nil {
			ids = append(ids, c)
		}
	}
	if len(ids) == 0 {
		return nil, bulkSummary{}, errors.New("カメラを選んでください")
	}
	all, err := s.st.StartedIn(ids, q.From, q.To)
	if err != nil {
		return nil, bulkSummary{}, err
	}
	var sel []store.Rec
	var sum bulkSummary
	for _, r := range all {
		wantCam := (q.Scope == "camera" || q.Scope == "both") && r.OnCam
		wantPC := (q.Scope == "pc" || q.Scope == "both") && r.Archived
		if !wantCam && !wantPC {
			continue
		}
		if wantCam && s.protected(r.Cam, r) { // the recording being written is never touched
			sum.Protected++
			continue
		}
		sel = append(sel, r)
		sum.Count++
		if wantCam {
			sum.CamCount++
			sum.CamBytes += r.Size
		}
		if wantPC {
			sum.PcCount++
			sum.PcBytes += r.ArchSize
		}
	}
	return sel, sum, nil
}

func (s *Server) bulkToken(q bulkReq, sum bulkSummary, ts int64) string {
	cams := append([]string(nil), q.Cams...)
	sort.Strings(cams)
	mac := hmac.New(sha256.New, []byte(s.cfg.Get().SessionSecret))
	fmt.Fprintf(mac, "bulk|%d|%d|%s|%s|%d|%d|%d|%d", q.From, q.To, strings.Join(cams, ","), q.Scope, sum.Count, sum.CamBytes, sum.PcBytes, ts)
	return strconv.FormatInt(ts, 10) + "." + hex.EncodeToString(mac.Sum(nil))
}

func (s *Server) handleBulkPreview(w http.ResponseWriter, r *http.Request) {
	var q bulkReq
	if !readJSON(w, r, &q) {
		return
	}
	_, sum, err := s.bulkSelect(q)
	if err != nil {
		httpErr(w, 400, err.Error())
		return
	}
	sum.Token = s.bulkToken(q, sum, time.Now().Unix())
	writeJSON(w, 200, sum)
}

func (s *Server) handleBulkDelete(w http.ResponseWriter, r *http.Request) {
	var q bulkReq
	if !readJSON(w, r, &q) {
		return
	}
	s.bulkMu.Lock()
	defer s.bulkMu.Unlock()
	sel, sum, err := s.bulkSelect(q)
	if err != nil {
		httpErr(w, 400, err.Error())
		return
	}
	tsStr, _, _ := strings.Cut(q.Token, ".")
	ts, _ := strconv.ParseInt(tsStr, 10, 64)
	if q.Token == "" || time.Now().Unix()-ts > 600 || !hmac.Equal([]byte(q.Token), []byte(s.bulkToken(q, sum, ts))) {
		httpErr(w, 409, "内容が変わったか、確認の期限が切れました。もう一度「対象を確認」から行ってください")
		return
	}
	res := map[string]any{}
	var delCam, failCam, delPC, failPC int
	byCam := map[string][]store.Rec{}
	for _, rc := range sel {
		byCam[rc.Cam] = append(byCam[rc.Cam], rc)
	}
	for id, recs := range byCam {
		cs := s.cam(id)
		var names []string
		for _, rc := range recs {
			if rc.OnCam && (q.Scope == "camera" || q.Scope == "both") {
				names = append(names, rc.Name)
			}
		}
		for i := 0; i < len(names); i += 50 {
			batch := names[i:min(i+50, len(names))]
			ctx, cancel := context.WithTimeout(r.Context(), 60*time.Second)
			deleted, failed, err := cs.client.Delete(ctx, batch)
			cancel()
			if err != nil {
				failCam += len(batch)
				continue
			}
			delCam += len(deleted)
			failCam += len(failed)
			for _, n := range deleted {
				s.mgr.Remove(id, n)
			}
			_ = s.st.MarkGoneFromCamera(id, deleted)
		}
		for _, rc := range recs {
			if rc.Archived && (q.Scope == "pc" || q.Scope == "both") {
				if err := s.removeArchived(rc); err != nil {
					failPC++
				} else {
					delPC++
				}
				s.mgr.Remove(id, rc.Name)
			}
		}
		s.kickPoll(cs)
	}
	res["deletedCamera"], res["failedCamera"], res["deletedPc"], res["failedPc"] = delCam, failCam, delPC, failPC
	writeJSON(w, 200, res)
}

// ---- settings ----

func (s *Server) handleSettingsGet(w http.ResponseWriter, r *http.Request) {
	c := s.cfg.Get()
	out := map[string]any{
		"port": c.Port, "bind": c.Bind, "pollSeconds": c.PollSeconds, "cameraUtcOffsetMinutes": c.CameraUTCOffset,
		"lanPassword": c.LANPassword, "cameras": append([]config.Camera{}, c.Cameras...),
		"external": map[string]any{"enabled": c.External.Enabled, "domain": c.External.Domain, "port": c.External.Port,
			"tokenSet": c.External.Token != "", "passwordSet": c.External.PasswordHash != "", "ipCheckUrl": c.External.IPCheckURL},
		"archive":  c.Archive,
		"cache":    map[string]any{"dir": c.Cache.Dir, "maxMB": c.Cache.MaxMB},
		"dataDir":  s.dir,
		"firstRun": len(c.Cameras) == 0,
	}
	if s.certM != nil {
		out["cert"] = s.certM.Status()
	}
	writeJSON(w, 200, out)
}

type settingsIn struct {
	Port        int             `json:"port"`
	PollSeconds int             `json:"pollSeconds"`
	CamOffset   int             `json:"cameraUtcOffsetMinutes"`
	LANPassword bool            `json:"lanPassword"`
	Cameras     []config.Camera `json:"cameras"`
	External    struct {
		Enabled     bool   `json:"enabled"`
		Domain      string `json:"domain"`
		Token       string `json:"token"`
		Port        int    `json:"port"`
		NewPassword string `json:"newPassword"`
		IPCheckURL  string `json:"ipCheckUrl"`
	} `json:"external"`
	Archive struct {
		Enabled  bool    `json:"enabled"`
		Dir      string  `json:"dir"`
		KeepDays int     `json:"keepDays"`
		MaxGB    float64 `json:"maxGB"`
	} `json:"archive"`
	Cache struct {
		MaxMB int `json:"maxMB"`
	} `json:"cache"`
}

func (s *Server) handleSettingsPost(w http.ResponseWriter, r *http.Request) {
	var in settingsIn
	if !readJSON(w, r, &in) {
		return
	}
	old := s.cfg.Get()
	c := old
	c.Port, c.PollSeconds, c.CameraUTCOffset, c.LANPassword = in.Port, in.PollSeconds, in.CamOffset, in.LANPassword
	c.Cameras = nil
	for _, cam := range in.Cameras {
		cam.Name, cam.Host = strings.TrimSpace(cam.Name), strings.TrimSpace(cam.Host)
		c.Cameras = append(c.Cameras, cam)
	}
	c.External.Enabled = in.External.Enabled
	c.External.Domain = strings.ToLower(strings.TrimSpace(in.External.Domain))
	if t := strings.TrimSpace(in.External.Token); t != "" { // empty = keep the saved token
		c.External.Token = t
	}
	c.External.Port, c.External.IPCheckURL = in.External.Port, strings.TrimSpace(in.External.IPCheckURL)
	if in.External.NewPassword != "" {
		if err := c.SetPassword(in.External.NewPassword); err != nil {
			httpErr(w, 400, err.Error())
			return
		}
	}
	c.Archive.Enabled, c.Archive.KeepDays, c.Archive.MaxGB = in.Archive.Enabled, in.Archive.KeepDays, in.Archive.MaxGB
	if d := strings.TrimSpace(in.Archive.Dir); d != "" {
		c.Archive.Dir = d
	}
	c.Cache.MaxMB = in.Cache.MaxMB
	if c.LANPassword && c.External.PasswordHash == "" {
		httpErr(w, 400, "LAN でもパスワードを求めるには、パスワードを設定してください")
		return
	}
	if err := s.cfg.Set(c); err != nil {
		httpErr(w, 400, err.Error())
		return
	}
	s.applyConfig()
	if c.Archive.Enabled {
		s.reconcileArchive()
		for _, cs := range s.camList() {
			go s.archiveCam(cs)
		}
	}
	nc := s.cfg.Get()
	restart := nc.Port != old.Port || nc.Bind != old.Bind || nc.External.Enabled != old.External.Enabled ||
		nc.External.Port != old.External.Port || nc.External.Domain != old.External.Domain ||
		nc.External.Token != old.External.Token || nc.External.IPCheckURL != old.External.IPCheckURL
	writeJSON(w, 200, map[string]any{"ok": true, "restartNeeded": restart})
}

func (s *Server) handleTestCamera(w http.ResponseWriter, r *http.Request) {
	var in struct{ Host string }
	if !readJSON(w, r, &in) {
		return
	}
	if err := config.ValidateHost(in.Host); err != nil {
		httpErr(w, 400, err.Error())
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 8*time.Second)
	defer cancel()
	st, err := camera.New(strings.TrimSpace(in.Host)).Status(ctx)
	if err != nil {
		writeJSON(w, 200, map[string]any{"ok": false, "error": "つながりませんでした（アドレスとカメラの起動を確認してください）"})
		return
	}
	writeJSON(w, 200, map[string]any{"ok": true, "state": st["state"]})
}

func (s *Server) handleCertRetry(w http.ResponseWriter, r *http.Request) {
	if s.certM == nil {
		httpErr(w, 400, "外部公開がオフです")
		return
	}
	s.certM.Retry()
	writeJSON(w, 200, map[string]any{"ok": true})
}
