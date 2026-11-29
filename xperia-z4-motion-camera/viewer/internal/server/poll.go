package server

import (
	"context"
	"io"
	"os"
	"path/filepath"
	"time"

	"z4viewer/internal/camera"
	"z4viewer/internal/mp4"
	"z4viewer/internal/store"
)

// pollLoop keeps the index and the status of one camera up to date. A camera that is down is retried
// with a growing delay (5 s .. 30 s); everything else keeps working from the index meanwhile.
func (s *Server) pollLoop(ctx context.Context, cs *camState) {
	for ctx.Err() == nil {
		s.pollOnce(ctx, cs)
		cs.mu.Lock()
		down := cs.conn == "down"
		fails := cs.fails
		cs.mu.Unlock()
		cfg := s.cfg.Get()
		wait := time.Duration(cfg.PollSeconds) * time.Second
		if wait > 15*time.Second {
			wait = 15 * time.Second // status is light; the heavy listing has its own interval
		}
		if down {
			wait = time.Duration(min(5<<min(fails-1, 3), 30)) * time.Second
			if cfg.PollSeconds < 5 { // tests
				wait = time.Duration(cfg.PollSeconds) * time.Second
			}
		}
		select {
		case <-ctx.Done():
			return
		case <-cs.kick:
		case <-time.After(wait):
		}
	}
}

func (cs *camState) markFail(err error) {
	cs.mu.Lock()
	cs.fails++
	cs.lastErr = err.Error()
	if cs.fails >= 2 || cs.conn == "unknown" {
		cs.conn = "down"
	}
	cs.recsAt = time.Time{} // list again right after the camera comes back
	cs.mu.Unlock()
}

func (s *Server) pollOnce(ctx context.Context, cs *camState) {
	cctx, cancel := context.WithTimeout(ctx, 20*time.Second)
	defer cancel()
	st, err := cs.client.Status(cctx)
	if err != nil {
		cs.markFail(err)
		return
	}
	cs.mu.Lock()
	stateStr, _ := st["state"].(string)
	changed := stateStr != cs.lastSt
	cs.status, cs.lastSt = st, stateStr
	cs.conn, cs.fails, cs.lastErr, cs.lastOK = "ok", 0, "", time.Now()
	due := time.Since(cs.recsAt) >= time.Duration(s.cfg.Get().PollSeconds)*time.Second || changed
	cs.mu.Unlock()
	if !due {
		return
	}
	recs, err := cs.client.Recordings(cctx)
	if err != nil {
		cs.markFail(err)
		return
	}
	cfg := s.cfg.Get()
	list := make([]store.Listed, 0, len(recs))
	for _, r := range recs {
		t, ok := camera.StartTime(r.Name, cfg.CameraUTCOffset)
		if !ok {
			continue
		}
		list = append(list, store.Listed{Name: r.Name, Start: t.UnixMilli(), Dur: r.Duration, Size: r.Size})
	}
	if _, err := s.st.ApplyListing(cs.cam.ID, list, time.Now().UnixMilli()); err != nil {
		s.logf("索引の更新に失敗: %v", err)
		return
	}
	cs.mu.Lock()
	cs.recsAt, cs.recCount = time.Now(), len(list)
	cs.mu.Unlock()
	if cfg.Archive.Enabled {
		go s.archiveCam(cs)
	}
}

// kickPoll asks the poller to run now (after deleting recordings).
func (s *Server) kickPoll(cs *camState) {
	cs.mu.Lock()
	cs.recsAt = time.Time{}
	cs.mu.Unlock()
	select {
	case cs.kick <- struct{}{}:
	default:
	}
}

// protected reports whether r is the recording the camera is writing right now.
func (s *Server) protected(cam string, r store.Rec) bool {
	cs := s.cam(cam)
	if cs == nil || !r.OnCam {
		return false
	}
	cs.mu.Lock()
	rec := cs.lastSt == "recording"
	cs.mu.Unlock()
	if !rec {
		return false
	}
	n, ok, _ := s.st.Newest(cam)
	return ok && n.Name == r.Name
}

func (s *Server) archivePath(cam, name string) string {
	return filepath.Join(s.cfg.Get().Archive.Dir, cam, name)
}

// archiveCam copies new recordings of one camera to the archive folder (one at a time).
func (s *Server) archiveCam(cs *camState) {
	if !cs.arch.CompareAndSwap(false, true) {
		return
	}
	defer cs.arch.Store(false)
	for s.ctx.Err() == nil {
		cfg := s.cfg.Get()
		if !cfg.Archive.Enabled {
			return
		}
		since := time.Now().Add(-time.Duration(cfg.Archive.KeepDays) * 24 * time.Hour).UnixMilli()
		todo, err := s.st.NeedArchive(cs.cam.ID, since)
		if err != nil || len(todo) == 0 {
			return
		}
		var pick *store.Rec
		for i := range todo {
			if s.protected(cs.cam.ID, todo[i]) || s.wouldBeEvicted(todo[i]) {
				continue
			}
			pick = &todo[i]
			break
		}
		if pick == nil {
			return
		}
		// Viewing comes first: wait while somebody's playback or read-ahead uses the camera.
		for waited := 0; s.mgr.Active(cs.cam.ID) > 0 && waited < 240; waited++ {
			select {
			case <-s.ctx.Done():
				return
			case <-time.After(500 * time.Millisecond):
			}
		}
		if err := s.archiveOne(cs, *pick); err != nil {
			s.logf("録画の保存に失敗 (%s %s): %v", cs.cam.ID, pick.Name, err)
			return
		}
		s.retention()
	}
}

// wouldBeEvicted stops the archive from saving something the size limit would delete again at once.
func (s *Server) wouldBeEvicted(r store.Rec) bool {
	cfg := s.cfg.Get()
	all, err := s.st.ListArchived()
	if err != nil {
		return false
	}
	var total int64
	for _, a := range all {
		total += a.ArchSize
	}
	limit := int64(cfg.Archive.MaxGB * 1e9)
	if total+r.Size <= limit {
		return false
	}
	return len(all) == 0 || r.Start <= all[0].Start
}

func (s *Server) archiveOne(cs *camState, r store.Rec) error {
	e := s.mgr.Ensure(cs.cam.ID, r.Name, true)
	if err := e.Wait(s.ctx); err != nil {
		return err
	}
	dst := s.archivePath(cs.cam.ID, r.Name)
	if err := os.MkdirAll(filepath.Dir(dst), 0o700); err != nil {
		return err
	}
	if err := copyFile(e.Path(), dst); err != nil {
		return err
	}
	fi, err := os.Stat(dst)
	if err != nil {
		return err
	}
	dur := int64(-1)
	if d, err := mp4.DurationMs(dst); err == nil {
		dur = d
	}
	if resp, err := cs.client.Thumb(s.ctx, r.Name); err == nil { // keep the picture for the time the camera forgets it
		if resp.StatusCode == 200 {
			if f, err := os.Create(dst + ".jpg"); err == nil {
				_, _ = io.Copy(f, io.LimitReader(resp.Body, 1<<20))
				f.Close()
			}
		}
		resp.Body.Close()
	}
	return s.st.SetArchived(cs.cam.ID, r.Name, true, fi.Size(), dur)
}

func copyFile(src, dst string) error {
	in, err := os.Open(src)
	if err != nil {
		return err
	}
	defer in.Close()
	tmp := dst + ".part"
	out, err := os.OpenFile(tmp, os.O_CREATE|os.O_TRUNC|os.O_WRONLY, 0o600)
	if err != nil {
		return err
	}
	if _, err := io.Copy(out, in); err != nil {
		out.Close()
		os.Remove(tmp)
		return err
	}
	if err := out.Close(); err != nil {
		os.Remove(tmp)
		return err
	}
	return os.Rename(tmp, dst)
}

// retention deletes archived recordings that are older than the keep-days or over the size limit.
func (s *Server) retention() {
	s.retMu.Lock()
	defer s.retMu.Unlock()
	cfg := s.cfg.Get()
	if !cfg.Archive.Enabled {
		return
	}
	all, err := s.st.ListArchived() // oldest first
	if err != nil {
		return
	}
	cutoff := time.Now().Add(-time.Duration(cfg.Archive.KeepDays) * 24 * time.Hour).UnixMilli()
	var total int64
	for _, a := range all {
		total += a.ArchSize
	}
	limit := int64(cfg.Archive.MaxGB * 1e9)
	for _, a := range all {
		if a.Start >= cutoff && total <= limit {
			break
		}
		if err := s.removeArchived(a); err != nil {
			s.logf("古い保存録画を消せません: %v", err)
			continue
		}
		total -= a.ArchSize
	}
}

func (s *Server) removeArchived(a store.Rec) error {
	p := s.archivePath(a.Cam, a.Name)
	if err := os.Remove(p); err != nil && !os.IsNotExist(err) {
		return err
	}
	os.Remove(p + ".jpg")
	return s.st.SetArchived(a.Cam, a.Name, false, 0, -1)
}

// reconcileArchive makes the index agree with the files in the archive folder (after a reinstall,
// or when a file was removed by hand).
func (s *Server) reconcileArchive() {
	cfg := s.cfg.Get()
	all, err := s.st.ListArchived()
	if err != nil {
		return
	}
	known := map[string]bool{}
	for _, a := range all {
		if _, err := os.Stat(s.archivePath(a.Cam, a.Name)); err != nil {
			_ = s.st.SetArchived(a.Cam, a.Name, false, 0, -1)
			continue
		}
		known[a.Cam+"/"+a.Name] = true
	}
	for _, cam := range cfg.Cameras {
		ents, _ := os.ReadDir(filepath.Join(cfg.Archive.Dir, cam.ID))
		for _, de := range ents {
			if de.IsDir() || !camera.ValidName(de.Name()) || known[cam.ID+"/"+de.Name()] {
				continue
			}
			t, ok := camera.StartTime(de.Name(), cfg.CameraUTCOffset)
			fi, err := de.Info()
			if !ok || err != nil {
				continue
			}
			dur := int64(-1)
			if d, err := mp4.DurationMs(filepath.Join(cfg.Archive.Dir, cam.ID, de.Name())); err == nil {
				dur = d
			}
			_ = s.st.AddArchiveOnly(store.Rec{Cam: cam.ID, Name: de.Name(), Start: t.UnixMilli(), Dur: dur, Size: fi.Size(), ArchSize: fi.Size()})
		}
	}
}

// housekeeping runs retention periodically and starts archiving for cameras with a backlog.
func (s *Server) housekeeping() {
	t := time.NewTicker(10 * time.Minute)
	defer t.Stop()
	for {
		select {
		case <-s.ctx.Done():
			return
		case <-t.C:
			s.retention()
			if s.cfg.Get().Archive.Enabled {
				for _, cs := range s.camList() {
					go s.archiveCam(cs)
				}
			}
		}
	}
}

