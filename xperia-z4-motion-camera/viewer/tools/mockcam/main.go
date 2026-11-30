// mockcam runs stand-in cameras for the browser checks (e2e/run.js). Recordings are WebM files that
// are announced as .mp4 names, so Chromium (which cannot play H.264) can play them.
//
//	mockcam -media DIR -base 18081 -n 3 -ctl 18099 -many 0
//
// Control (HTTP on -ctl): /down/N /up/N /remove/N/NAME /state/N/STATE /pin/N/PIN /pintries/N /names/N /hits/N /streams/N /add/N/NAME/CLIP/DURMS
package main

import (
	"flag"
	"fmt"
	"image/color"
	"log"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"

	"z4viewer/internal/mockcam"
)

func name(t time.Time, n int) string {
	j := t.In(time.FixedZone("j", 9*3600))
	if n > 0 {
		return fmt.Sprintf("%s_%d.mp4", j.Format("20060102_150405"), n)
	}
	return j.Format("20060102_150405") + ".mp4"
}

func main() {
	media := flag.String("media", "", "folder with clip1.webm clip2.webm clip3.webm")
	base := flag.Int("base", 18081, "first camera port")
	n := flag.Int("n", 3, "number of cameras")
	ctl := flag.Int("ctl", 18099, "control port")
	many := flag.Int("many", 0, "extra old recordings for camera 1 (scale test)")
	flag.Parse()
	clips := map[string][]byte{}
	for _, c := range []string{"clip1", "clip2", "clip3"} {
		b, err := os.ReadFile(filepath.Join(*media, c+".webm"))
		if err != nil {
			log.Fatal(err)
		}
		clips[c] = b
	}
	cols := []color.RGBA{{60, 120, 220, 255}, {50, 170, 110, 255}, {210, 140, 50, 255}}
	var cams []*mockcam.Camera
	now := time.Now()
	for i := 0; i < *n; i++ {
		c := mockcam.New(cols[i%3])
		c.SetContentType("video/webm")
		cams = append(cams, c)
		go func(i int, c *mockcam.Camera) {
			log.Fatal(http.ListenAndServe("127.0.0.1:"+strconv.Itoa(*base+i), c.Handler()))
		}(i, c)
	}
	add := func(i int, t time.Time, clip string, dur int64) { cams[i].Add(name(t, 0), clips[clip], dur) }
	// camera 1: three back-to-back 10 s recordings 12 minutes ago, and one 5 minutes ago
	t0 := now.Add(-12 * time.Minute).Truncate(time.Second)
	add(0, t0, "clip1", 10000)
	add(0, t0.Add(10*time.Second), "clip2", 10000)
	add(0, t0.Add(20*time.Second), "clip3", 10000)
	add(0, now.Add(-5*time.Minute).Truncate(time.Second), "clip2", 10000)
	add(0, now.Add(-2*time.Hour).Truncate(time.Second), "clip1", 10000)
	// camera 2: overlaps the first chain (starts 5 s later), and one 30 minutes ago
	if *n > 1 {
		add(1, t0.Add(5*time.Second), "clip3", 10000)
		add(1, t0.Add(15*time.Second), "clip1", 10000)
		add(1, now.Add(-30*time.Minute).Truncate(time.Second), "clip2", 10000)
	}
	// camera 3: nothing around the chain (black there), one recording 3 hours ago
	if *n > 2 {
		add(2, now.Add(-3*time.Hour).Truncate(time.Second), "clip3", 10000)
	}
	for i := 0; i < *many; i++ { // scale: one recording every ~2.5 minutes for days
		add(0, now.Add(-4*time.Hour-time.Duration(i)*150*time.Second).Truncate(time.Second), "clip1", 10000)
	}
	mux := http.NewServeMux()
	idx := func(s string) *mockcam.Camera {
		i, err := strconv.Atoi(s)
		if err != nil || i < 1 || i > len(cams) {
			return nil
		}
		return cams[i-1]
	}
	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) {
		p := strings.Split(strings.Trim(r.URL.Path, "/"), "/")
		if len(p) < 2 || idx(p[1]) == nil {
			http.NotFound(w, r)
			return
		}
		c := idx(p[1])
		switch p[0] {
		case "down":
			c.SetDown(true)
		case "up":
			c.SetDown(false)
		case "remove":
			c.Remove(p[2])
		case "state":
			c.SetState(p[2])
		case "pin":
			c.SetPin(p[2])
		case "pintries":
			fmt.Fprintln(w, c.PinTries())
			return
		case "names":
			fmt.Fprintln(w, strings.Join(c.Names(), "\n"))
			return
		case "hits":
			fmt.Fprintln(w, c.Hits("/rec/"))
			return
		case "streams":
			fmt.Fprintln(w, c.OpenStreams())
			return
		case "add":
			d, _ := strconv.ParseInt(p[4], 10, 64)
			c.Add(p[2], clips[p[3]], d)
		}
		fmt.Fprintln(w, "ok")
	})
	log.Fatal(http.ListenAndServe("127.0.0.1:"+strconv.Itoa(*ctl), mux))
}
