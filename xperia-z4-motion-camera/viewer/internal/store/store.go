// Package store is the persistent index of recordings (SQLite via the pure-Go modernc.org/sqlite
// driver: no cgo and no DLL, it is compiled into the single exe).
package store

import (
	"database/sql"
	"sync"
	"sync/atomic"
	"time"

	_ "modernc.org/sqlite"
)

// UnknownDurMs is the length assumed for drawing when the camera reports duration -1.
const UnknownDurMs = 60_000

// Rec is one recording of one camera, as known by the index.
type Rec struct {
	Cam      string `json:"cam"`
	Name     string `json:"name"`
	Start    int64  `json:"start"`    // ms since epoch
	Dur      int64  `json:"dur"`      // ms, -1 unknown
	Size     int64  `json:"size"`     // size on the camera
	OnCam    bool   `json:"onCam"`    // still on the camera at the last check
	Archived bool   `json:"archived"` // a copy exists in the archive folder
	ArchSize int64  `json:"archSize"`
	Seen     int64  `json:"seen"` // last time the camera listed it (ms)
}

// EffDur is the length used to decide overlaps and bar widths.
func (r Rec) EffDur() int64 {
	if r.Dur < 0 {
		return UnknownDurMs
	}
	return r.Dur
}

// Store wraps the database.
type Store struct {
	wmu     sync.Mutex // one writer at a time: avoids SQLITE_BUSY when several cameras update at once
	db      *sql.DB
	version atomic.Int64
}

// Open opens (and creates) the index at path.
func Open(path string) (*Store, error) {
	db, err := sql.Open("sqlite", "file:"+path+"?_txlock=immediate&_pragma=busy_timeout(5000)&_pragma=journal_mode(WAL)&_pragma=synchronous(NORMAL)")
	if err != nil {
		return nil, err
	}
	db.SetMaxOpenConns(4)
	_, err = db.Exec(`CREATE TABLE IF NOT EXISTS recordings(
		cam TEXT NOT NULL, name TEXT NOT NULL, start INTEGER NOT NULL, dur INTEGER NOT NULL,
		size INTEGER NOT NULL, on_cam INTEGER NOT NULL, archived INTEGER NOT NULL DEFAULT 0,
		arch_size INTEGER NOT NULL DEFAULT 0, seen INTEGER NOT NULL DEFAULT 0,
		PRIMARY KEY(cam,name)) WITHOUT ROWID;
		CREATE INDEX IF NOT EXISTS rec_start ON recordings(cam,start);`)
	if err != nil {
		db.Close()
		return nil, err
	}
	s := &Store{db: db}
	s.version.Store(time.Now().UnixMilli()) // small enough for JSON numbers in JavaScript (2^53)
	return s, nil
}

// Close closes the database.
func (s *Store) Close() error { return s.db.Close() }

// Version changes whenever the index changes (the screen polls it).
func (s *Store) Version() int64 { return s.version.Load() }
func (s *Store) bump()          { s.version.Add(1) }

// Listed is one entry of a camera's listing.
type Listed struct {
	Name  string
	Start int64
	Dur   int64
	Size  int64
}

// ApplyListing records a successful /api/recordings of cam: entries are inserted or refreshed,
// entries that the camera no longer lists are marked "not on camera", and rows that are neither on
// the camera nor archived are dropped. It returns true when something changed.
func (s *Store) ApplyListing(cam string, list []Listed, now int64) (bool, error) {
	s.wmu.Lock()
	defer s.wmu.Unlock()
	tx, err := s.db.Begin()
	if err != nil {
		return false, err
	}
	defer tx.Rollback()
	changed := false
	cur := map[string]Rec{}
	rows, err := tx.Query(`SELECT name,dur,size,on_cam FROM recordings WHERE cam=?`, cam)
	if err != nil {
		return false, err
	}
	for rows.Next() {
		var r Rec
		var on int
		if err := rows.Scan(&r.Name, &r.Dur, &r.Size, &on); err != nil {
			rows.Close()
			return false, err
		}
		r.OnCam = on == 1
		cur[r.Name] = r
	}
	rows.Close()
	listed := map[string]bool{}
	for _, l := range list {
		listed[l.Name] = true
		old, ok := cur[l.Name]
		if ok && old.OnCam && old.Dur == l.Dur && old.Size == l.Size {
			continue
		}
		dur := l.Dur
		// keep a duration learned from the file itself when the camera says "unknown"
		if ok && dur < 0 && old.Dur >= 0 && old.Size == l.Size {
			dur = old.Dur
		}
		if _, err := tx.Exec(`INSERT INTO recordings(cam,name,start,dur,size,on_cam,seen) VALUES(?,?,?,?,?,1,?)
			ON CONFLICT(cam,name) DO UPDATE SET dur=?, size=?, on_cam=1, seen=?`,
			cam, l.Name, l.Start, dur, l.Size, now, dur, l.Size, now); err != nil {
			return false, err
		}
		changed = true
	}
	for name, r := range cur {
		if r.OnCam && !listed[name] {
			if _, err := tx.Exec(`UPDATE recordings SET on_cam=0 WHERE cam=? AND name=?`, cam, name); err != nil {
				return false, err
			}
			changed = true
		}
	}
	if _, err := tx.Exec(`DELETE FROM recordings WHERE cam=? AND on_cam=0 AND archived=0`, cam); err != nil {
		return false, err
	}
	if err := tx.Commit(); err != nil {
		return false, err
	}
	if changed {
		s.bump()
	}
	return changed, nil
}

const cols = `cam,name,start,dur,size,on_cam,archived,arch_size,seen`

func scan(rows *sql.Rows) ([]Rec, error) {
	defer rows.Close()
	var out []Rec
	for rows.Next() {
		var r Rec
		var on, ar int
		if err := rows.Scan(&r.Cam, &r.Name, &r.Start, &r.Dur, &r.Size, &on, &ar, &r.ArchSize, &r.Seen); err != nil {
			return nil, err
		}
		r.OnCam, r.Archived = on == 1, ar == 1
		out = append(out, r)
	}
	return out, rows.Err()
}

// Range returns the recordings of cams that overlap [from,to) in ms, oldest first.
func (s *Store) Range(cams []string, from, to int64) ([]Rec, error) {
	var out []Rec
	for _, cam := range cams {
		// A recording is at most a few hours long; the lower bound keeps the index scan short.
		rows, err := s.db.Query(`SELECT `+cols+` FROM recordings WHERE cam=? AND start<? AND start>?
			AND start+(CASE WHEN dur<0 THEN ? ELSE dur END)>? ORDER BY start,name`,
			cam, to, from-12*3600*1000, UnknownDurMs, from)
		if err != nil {
			return nil, err
		}
		rs, err := scan(rows)
		if err != nil {
			return nil, err
		}
		out = append(out, rs...)
	}
	return out, nil
}

// StartedIn returns recordings of cams whose start lies in [from,to), oldest first.
func (s *Store) StartedIn(cams []string, from, to int64) ([]Rec, error) {
	var out []Rec
	for _, cam := range cams {
		rows, err := s.db.Query(`SELECT `+cols+` FROM recordings WHERE cam=? AND start>=? AND start<? ORDER BY start,name`, cam, from, to)
		if err != nil {
			return nil, err
		}
		rs, err := scan(rows)
		if err != nil {
			return nil, err
		}
		out = append(out, rs...)
	}
	return out, nil
}

// Get returns one recording.
func (s *Store) Get(cam, name string) (Rec, bool, error) {
	rows, err := s.db.Query(`SELECT `+cols+` FROM recordings WHERE cam=? AND name=?`, cam, name)
	if err != nil {
		return Rec{}, false, err
	}
	rs, err := scan(rows)
	if err != nil || len(rs) == 0 {
		return Rec{}, false, err
	}
	return rs[0], true, nil
}

// Newest returns the newest recording of cam that is on the camera.
func (s *Store) Newest(cam string) (Rec, bool, error) {
	rows, err := s.db.Query(`SELECT `+cols+` FROM recordings WHERE cam=? AND on_cam=1 ORDER BY start DESC,name DESC LIMIT 1`, cam)
	if err != nil {
		return Rec{}, false, err
	}
	rs, err := scan(rows)
	if err != nil || len(rs) == 0 {
		return Rec{}, false, err
	}
	return rs[0], true, nil
}

// NeedArchive lists on-camera recordings of cam without a local copy, oldest first, started after since.
func (s *Store) NeedArchive(cam string, since int64) ([]Rec, error) {
	rows, err := s.db.Query(`SELECT `+cols+` FROM recordings WHERE cam=? AND on_cam=1 AND archived=0 AND start>=? ORDER BY start,name`, cam, since)
	if err != nil {
		return nil, err
	}
	return scan(rows)
}

// SetArchived marks a local copy as present (size>0) or gone. A learned duration is stored too.
func (s *Store) SetArchived(cam, name string, archived bool, size, dur int64) error {
	s.wmu.Lock()
	defer s.wmu.Unlock()
	a := 0
	if archived {
		a = 1
	}
	_, err := s.db.Exec(`UPDATE recordings SET archived=?, arch_size=?, dur=CASE WHEN dur<0 AND ?>=0 THEN ? ELSE dur END WHERE cam=? AND name=?`, a, size, dur, dur, cam, name)
	if err == nil {
		s.bump()
		_, err = s.db.Exec(`DELETE FROM recordings WHERE cam=? AND name=? AND on_cam=0 AND archived=0`, cam, name)
	}
	return err
}

// AddArchiveOnly inserts a recording that exists only as a local file (found when scanning the archive folder).
func (s *Store) AddArchiveOnly(r Rec) error {
	s.wmu.Lock()
	defer s.wmu.Unlock()
	_, err := s.db.Exec(`INSERT INTO recordings(cam,name,start,dur,size,on_cam,archived,arch_size,seen) VALUES(?,?,?,?,?,0,1,?,0)
		ON CONFLICT(cam,name) DO UPDATE SET archived=1, arch_size=?`, r.Cam, r.Name, r.Start, r.Dur, r.ArchSize, r.ArchSize, r.ArchSize)
	if err == nil {
		s.bump()
	}
	return err
}

// MarkGoneFromCamera records that the camera deleted the recordings (done by our own bulk delete).
func (s *Store) MarkGoneFromCamera(cam string, names []string) error {
	s.wmu.Lock()
	defer s.wmu.Unlock()
	for _, n := range names {
		if _, err := s.db.Exec(`UPDATE recordings SET on_cam=0 WHERE cam=? AND name=?`, cam, n); err != nil {
			return err
		}
		if _, err := s.db.Exec(`DELETE FROM recordings WHERE cam=? AND name=? AND archived=0`, cam, n); err != nil {
			return err
		}
	}
	s.bump()
	return nil
}

// ListArchived returns all archived recordings, oldest first.
func (s *Store) ListArchived() ([]Rec, error) {
	rows, err := s.db.Query(`SELECT ` + cols + ` FROM recordings WHERE archived=1 ORDER BY start,name`)
	if err != nil {
		return nil, err
	}
	return scan(rows)
}

// Counts returns the number of rows and the archive totals.
func (s *Store) Counts() (total, onCam, archived int, archBytes int64, err error) {
	err = s.db.QueryRow(`SELECT COUNT(*), COALESCE(SUM(on_cam),0), COALESCE(SUM(archived),0), COALESCE(SUM(CASE WHEN archived=1 THEN arch_size ELSE 0 END),0) FROM recordings`).
		Scan(&total, &onCam, &archived, &archBytes)
	return
}

// PruneCameras removes rows of cameras that no longer exist (archive-less rows only).
func (s *Store) PruneCameras(keep []string) error {
	s.wmu.Lock()
	defer s.wmu.Unlock()
	rows, err := s.db.Query(`SELECT DISTINCT cam FROM recordings`)
	if err != nil {
		return err
	}
	var all []string
	for rows.Next() {
		var c string
		_ = rows.Scan(&c)
		all = append(all, c)
	}
	rows.Close()
	isKept := map[string]bool{}
	for _, k := range keep {
		isKept[k] = true
	}
	for _, c := range all {
		if !isKept[c] {
			if _, err := s.db.Exec(`UPDATE recordings SET on_cam=0 WHERE cam=?`, c); err != nil {
				return err
			}
			if _, err := s.db.Exec(`DELETE FROM recordings WHERE cam=? AND archived=0`, c); err != nil {
				return err
			}
		}
	}
	s.bump()
	return nil
}
