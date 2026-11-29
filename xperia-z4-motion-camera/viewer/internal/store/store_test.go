package store

import (
	"fmt"
	"path/filepath"
	"testing"
)

func open(t *testing.T) (*Store, string) {
	p := filepath.Join(t.TempDir(), "i.db")
	s, err := Open(p)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { s.Close() })
	return s, p
}

func TestListingLifecycle(t *testing.T) {
	s, p := open(t)
	v0 := s.Version()
	ch, err := s.ApplyListing("c1", []Listed{{"a.mp4", 1000, 5000, 10}, {"b.mp4", 10000, -1, 20}}, 1)
	if err != nil || !ch || s.Version() == v0 {
		t.Fatal("新規の反映", err, ch)
	}
	v1 := s.Version()
	if ch, _ := s.ApplyListing("c1", []Listed{{"a.mp4", 1000, 5000, 10}, {"b.mp4", 10000, -1, 20}}, 2); ch || s.Version() != v1 {
		t.Fatal("変化がないのに更新された")
	}
	// a learned duration is kept while the camera still says -1 for the same size
	_ = s.SetArchived("c1", "b.mp4", true, 20, 7000)
	s.ApplyListing("c1", []Listed{{"a.mp4", 1000, 5000, 10}, {"b.mp4", 10000, -1, 20}}, 3)
	if r, _, _ := s.Get("c1", "b.mp4"); r.Dur != 7000 {
		t.Fatalf("学んだ長さが消えた: %d", r.Dur)
	}
	// the camera drops a.mp4 (not archived: gone) and b.mp4 (archived: stays, off camera)
	s.ApplyListing("c1", nil, 4)
	if _, ok, _ := s.Get("c1", "a.mp4"); ok {
		t.Fatal("カメラにもパソコンにもない録画が残っている")
	}
	r, ok, _ := s.Get("c1", "b.mp4")
	if !ok || r.OnCam || !r.Archived {
		t.Fatalf("保存済みの録画: %+v", r)
	}
	// persists across reopen
	s.Close()
	s2, err := Open(p)
	if err != nil {
		t.Fatal(err)
	}
	defer s2.Close()
	if r, ok, _ := s2.Get("c1", "b.mp4"); !ok || !r.Archived {
		t.Fatal("再起動で索引が消えた")
	}
}

func TestRangeOverlapAndScale(t *testing.T) {
	s, _ := open(t)
	var l []Listed
	for i := 0; i < 5000; i++ { // thousands of recordings
		l = append(l, Listed{fmt.Sprintf("r%05d.mp4", i), int64(i) * 60000, 30000, 1})
	}
	s.ApplyListing("c1", l, 1)
	s.ApplyListing("c2", []Listed{{"x.mp4", 100000, 5000, 1}}, 1)
	got, err := s.Range([]string{"c1"}, 600000+29000, 600000+31000) // only the tail of r00010 and nothing of r00011
	if err != nil || len(got) != 1 || got[0].Name != "r00010.mp4" {
		t.Fatalf("重なり: %v %v", got, err)
	}
	if got, _ := s.Range([]string{"c1", "c2"}, 0, 1<<40); len(got) != 5001 {
		t.Fatalf("全件: %d", len(got))
	}
	if got, _ := s.StartedIn([]string{"c1"}, 0, 60000*10); len(got) != 10 {
		t.Fatalf("開始時刻での範囲: %d", len(got))
	}
	// unknown duration still has a drawable length
	s.ApplyListing("c3", []Listed{{"u.mp4", 1000000, -1, 1}}, 1)
	if got, _ := s.Range([]string{"c3"}, 1000000+UnknownDurMs-1, 1000000+UnknownDurMs+5); len(got) != 1 {
		t.Fatal("長さ不明の録画が描画範囲に入らない")
	}
	if n, ok, _ := s.Newest("c1"); !ok || n.Name != "r04999.mp4" {
		t.Fatalf("最新: %v", n)
	}
}

func BenchmarkRange5000(b *testing.B) {
	s, err := Open(filepath.Join(b.TempDir(), "i.db"))
	if err != nil {
		b.Fatal(err)
	}
	defer s.Close()
	var l []Listed
	for i := 0; i < 5000; i++ {
		l = append(l, Listed{fmt.Sprintf("r%05d.mp4", i), int64(i) * 60000, 30000, 1})
	}
	s.ApplyListing("c1", l, 1)
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		s.Range([]string{"c1"}, 0, 86400000)
	}
}
