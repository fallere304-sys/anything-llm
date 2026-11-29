package mp4

import (
	"os"
	"os/exec"
	"path/filepath"
	"testing"
)

func TestDurationOfRealFile(t *testing.T) {
	if _, err := exec.LookPath("ffmpeg"); err != nil {
		t.Skip("ffmpeg がありません")
	}
	dir := t.TempDir()
	for name, flags := range map[string][]string{"fast.mp4": {"-movflags", "+faststart"}, "tail.mp4": nil} { // moov at the start / at the end
		p := filepath.Join(dir, name)
		args := append([]string{"-y", "-loglevel", "error", "-f", "lavfi", "-i", "testsrc=size=160x120:rate=10", "-t", "3", "-c:v", "libx264", "-pix_fmt", "yuv420p"}, flags...)
		if err := exec.Command("ffmpeg", append(args, p)...).Run(); err != nil {
			t.Fatal(err)
		}
		d, err := DurationMs(p)
		if err != nil || d < 2900 || d > 3200 {
			t.Fatalf("%s: %d %v", name, d, err)
		}
	}
	bad := filepath.Join(dir, "bad.mp4")
	os.WriteFile(bad, []byte("not an mp4 at all, really"), 0o600)
	if _, err := DurationMs(bad); err == nil {
		t.Fatal("壊れたファイルでエラーにならない")
	}
}
