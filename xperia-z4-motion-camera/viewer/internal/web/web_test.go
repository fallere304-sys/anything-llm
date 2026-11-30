package web

import (
	"io"
	"net/http/httptest"
	"strings"
	"testing"
)

func get(t *testing.T, path string) string {
	t.Helper()
	rec := httptest.NewRecorder()
	Handler().ServeHTTP(rec, httptest.NewRequest("GET", path, nil))
	if rec.Code != 200 {
		t.Fatalf("%s: status %d", path, rec.Code)
	}
	b, _ := io.ReadAll(rec.Body)
	return string(b)
}

// The playback speed buttons (1, 2, 3, 5, 10x) are part of the screen shared with the Android app.
func TestSpeedButtonsAndKeys(t *testing.T) {
	html := get(t, "/")
	for _, r := range []string{"1", "2", "3", "5", "10"} {
		if !strings.Contains(html, `data-rate="`+r+`"`) || !strings.Contains(html, ">"+r+"倍<") {
			t.Errorf("speed button %sx missing", r)
		}
	}
	js := get(t, "/app.js")
	for _, want := range []string{"S.rate", "setRate", "ev.key === '['", "ev.key === ']'", "T.preloadLead(S.rate)"} {
		if !strings.Contains(js, want) {
			t.Errorf("app.js lacks %q", want)
		}
	}
	tl := get(t, "/timeline.js")
	if !strings.Contains(tl, "RATES = [1, 2, 3, 5, 10]") {
		t.Error("timeline.js lacks the rate list")
	}
}

// The screen must work under a sub-path (the app serves it at /viewer/): no absolute /api/ URLs outside BASE.
func TestAPIPathsAreRelativeToBase(t *testing.T) {
	js := get(t, "/app.js")
	for i, line := range strings.Split(js, "\n") {
		if strings.Contains(line, "'/api/") && !strings.Contains(line, "BASE +") && !strings.Contains(line, "api('/api/") && !strings.Contains(line, "api(path") && !strings.Contains(line, "path !== '/api/login'") {
			t.Errorf("app.js:%d uses an absolute /api/ URL: %s", i+1, strings.TrimSpace(line))
		}
	}
}

func TestSkipGapsControl(t *testing.T) {
	html := get(t, "/")
	if !strings.Contains(html, `id="skipGaps"`) || !strings.Contains(html, "空白をスキップ") {
		t.Error("skip-gaps switch missing")
	}
	js := get(t, "/app.js")
	for _, want := range []string{"autoSkip", "T.gapInfo", "z4.skipGaps", "T.backTarget"} {
		if !strings.Contains(js, want) {
			t.Errorf("app.js lacks %q", want)
		}
	}
	if !strings.Contains(get(t, "/timeline.js"), "function gapInfo") {
		t.Error("timeline.js lacks gapInfo")
	}
}

// The camera's kiosk PIN is asked for in a dialog and sent once; it is never kept.
func TestMonitoringPinDialog(t *testing.T) {
	js := get(t, "/app.js")
	for _, want := range []string{"askPin", "pin_required", "pin_wrong", "pin_locked", "15分後"} {
		if !strings.Contains(js, want) {
			t.Errorf("app.js lacks %q", want)
		}
	}
	for _, bad := range []string{"localStorage.setItem('z4.pin", "sessionStorage", "?pin="} {
		if strings.Contains(js, bad) {
			t.Errorf("app.js must not contain %q", bad)
		}
	}
}
