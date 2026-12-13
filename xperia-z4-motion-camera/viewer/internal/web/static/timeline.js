// Pure timeline helpers (no DOM): used by the screen and tested in Node and in the browser.
(function (root, factory) {
  if (typeof module === 'object' && module.exports) module.exports = factory();
  else root.Z4T = factory();
}(typeof self !== 'undefined' ? self : this, function () {
  'use strict';
  var UNKNOWN_MS = 60000; // length assumed for a recording whose duration the camera does not know
  var FLAG_CAM = 1, FLAG_PC = 2, FLAG_REC = 4;

  // A timeline entry is [start, dur, flags, name, size], sorted by start.
  function effDur(e) { return e[1] < 0 ? UNKNOWN_MS : e[1]; }
  function endOf(e) { return e[0] + effDur(e); }

  // index of the first entry whose start is > t
  function upperBound(list, t) {
    var lo = 0, hi = list.length;
    while (lo < hi) { var mid = (lo + hi) >> 1; if (list[mid][0] <= t) lo = mid + 1; else hi = mid; }
    return lo;
  }

  // The entry that contains time t (latest start wins when two overlap), or null.
  function covering(list, t) {
    var i = upperBound(list, t) - 1;
    for (var k = 0; k < 4 && i >= 0; k++, i--) if (t < endOf(list[i])) return list[i];
    return null;
  }

  // The next entry starting after t, or null.
  function nextAfter(list, t) {
    var i = upperBound(list, t);
    return i < list.length ? list[i] : null;
  }

  // The following `n` entries after entry e (for read-ahead).
  function following(list, e, n) {
    var i = upperBound(list, e[0]);
    return list.slice(i, i + n);
  }

  // Is time t inside a recording of any camera? lists = one sorted list per camera.
  // Returns {covered: true} when at least one camera has a recording at t (nothing is skipped then), else
  // {covered: false, next: ms|null}, where next is the earliest start of a recording after t on any camera
  // (null when there is none: the end of everything that was recorded).
  function gapInfo(lists, t) {
    var next = null;
    for (var i = 0; i < lists.length; i++) {
      if (covering(lists[i], t)) return { covered: true, next: null };
      var n = nextAfter(lists[i], t);
      if (n && (next === null || n[0] < next)) next = n[0];
    }
    return { covered: false, next: next };
  }

  // Where a step back of `back` ms should land when time t is in no recording: near the end of the latest
  // recording that ended before t (otherwise playback would jump straight forward again). t itself when t is
  // inside a recording or nothing was recorded before it.
  function backTarget(lists, t, back) {
    var best = null;
    for (var i = 0; i < lists.length; i++) {
      if (covering(lists[i], t)) return t;
      for (var k = upperBound(lists[i], t) - 1, n = 0; n < 4 && k >= 0; k--, n++) {
        var e = lists[i][k];
        if (endOf(e) <= t && (!best || endOf(e) > endOf(best))) best = e;
      }
    }
    return best ? Math.max(best[0], endOf(best) - back) : t;
  }

  // Entries overlapping [a,b]: binary search for the first candidate, then walk (draws only what is visible).
  function visible(list, a, b) {
    var out = [];
    var i = Math.max(0, upperBound(list, a) - 4);
    for (; i < list.length && list[i][0] < b; i++) if (endOf(list[i]) > a) out.push(list[i]);
    return out;
  }

  // Merge visible entries into pixel segments: [x0, x1, flags, count, firstEntry]. Entries that touch the
  // same pixel columns and have the same flags collapse into one segment, so thousands of entries stay cheap.
  function segments(list, a, b, width) {
    var span = b - a, out = [], last = null;
    var vis = visible(list, a, b);
    for (var i = 0; i < vis.length; i++) {
      var e = vis[i];
      var x0 = (Math.max(e[0], a) - a) / span * width;
      var x1 = (Math.min(endOf(e), b) - a) / span * width;
      if (x1 - x0 < 1) x1 = x0 + 1;
      var f = e[2] & 3;
      if (last && last[2] === f && x0 <= last[1] + 0.5) { if (x1 > last[1]) last[1] = x1; last[3]++; }
      else { last = [x0, x1, f, 1, e]; out.push(last); }
    }
    return out;
  }

  // Seconds into the recording for time t.
  function offsetSec(e, t) { return (t - e[0]) / 1000; }

  // Playback speeds offered on the screen. The clock runs `rate` times faster than real time and every
  // <video> follows it, so all cameras stay on one time axis.
  var RATES = [1, 2, 3, 5, 10];
  function normRate(r) { r = Number(r); return RATES.indexOf(r) >= 0 ? r : 1; }
  function nextRate(r, dir) {
    var i = RATES.indexOf(normRate(r)) + (dir < 0 ? -1 : 1);
    return RATES[Math.max(0, Math.min(RATES.length - 1, i))];
  }
  // How far (timeline ms) before the end of a recording the next one is loaded into the standby slot.
  // The higher the speed, the less real time is left, so the look-ahead grows with it (about 12 s real time).
  function preloadLead(rate) { return Math.max(45000, normRate(rate) * 12000); }
  // Seconds of a recording that a seek takes to be useful: hold the last frame instead of seeking past the end.
  var MAX_VIDEO_RATE = 16;

  // Drift handling for one <video>: returns {seek: seconds|null, rate: number}.
  // `cur`/`want` are video seconds; `rate` is the playback speed (default 1). Small drift is absorbed by a
  // slightly faster/slower playbackRate, large drift by a seek. At higher speeds the video moves `rate` seconds
  // per second, so the tolerances (in video seconds) scale with it and the correction is relative.
  function syncAction(cur, want, playing, rate) {
    var r = normRate(rate || 1);
    var diff = cur - want; // >0: video is ahead of the clock
    var ad = Math.abs(diff);
    if (!playing) return { seek: ad > 0.04 ? want : null, rate: 1 };
    if (ad > 0.6 * r) return { seek: want, rate: r };
    if (ad > 0.12 * r) return { seek: null, rate: Math.min(MAX_VIDEO_RATE, r * Math.max(0.85, Math.min(1.15, 1 - diff / r * 0.6))) };
    return { seek: null, rate: r };
  }

  var STEPS = [1, 5, 10, 15, 30, 60, 300, 600, 900, 1800, 3600, 7200, 21600, 43200, 86400, 172800, 604800].map(function (s) { return s * 1000; });
  // Tick spacing (ms) giving about one label per 110 px.
  function tickStep(span, width) {
    var want = span / Math.max(1, width / 110);
    for (var i = 0; i < STEPS.length; i++) if (STEPS[i] >= want) return STEPS[i];
    return STEPS[STEPS.length - 1];
  }

  function p2(n) { return (n < 10 ? '0' : '') + n; }
  var DOW = ['日', '月', '火', '水', '木', '金', '土'];
  // Every time on the screen is Japan time (UTC+9, no daylight saving), whatever zone the viewing device is set
  // to: shift by 9 hours and read the UTC fields.
  var JST_MS = 9 * 3600000;
  function jst(t) { return new Date(t + JST_MS); }
  function fmtClock(t, sec) { var d = jst(t); return p2(d.getUTCHours()) + ':' + p2(d.getUTCMinutes()) + (sec ? ':' + p2(d.getUTCSeconds()) : ''); }
  function fmtDate(t) { var d = jst(t); return d.getUTCFullYear() + '/' + p2(d.getUTCMonth() + 1) + '/' + p2(d.getUTCDate()) + '（' + DOW[d.getUTCDay()] + '）'; }
  function isMidnight(t) { return (t + JST_MS) % 86400000 === 0; }
  function fmtDay(t) { var d = jst(t); return (d.getUTCMonth() + 1) + '/' + d.getUTCDate(); }
  // Times (ms) of the axis ticks in [a, b): whole multiples of `step` counted on the Japan clock.
  function ticks(a, b, step) {
    var out = [];
    for (var t = Math.ceil((a + JST_MS) / step) * step - JST_MS; t < b; t += step) out.push(t);
    return out;
  }
  function fmtFull(t) { return fmtDate(t) + ' ' + fmtClock(t, true); }
  function fmtDur(ms) {
    if (ms < 0) return '長さ不明';
    var s = Math.round(ms / 1000), m = Math.floor(s / 60);
    return m > 0 ? m + '分' + p2(s % 60) + '秒' : s + '秒';
  }
  function fmtBytes(n) {
    if (n >= 1e9) return (n / 1e9).toFixed(2) + ' GB';
    if (n >= 1e6) return (n / 1e6).toFixed(1) + ' MB';
    if (n >= 1e3) return Math.round(n / 1e3) + ' kB';
    return n + ' B';
  }
  // value for <input type="datetime-local">, read and written as Japan time
  function toInput(t) { var d = jst(t); return d.getUTCFullYear() + '-' + p2(d.getUTCMonth() + 1) + '-' + p2(d.getUTCDate()) + 'T' + fmtClock(t, true); }
  function fromInput(v) {
    var m = /^(\d{4})-(\d\d)-(\d\d)T(\d\d):(\d\d)(?::(\d\d))?/.exec(v || '');
    return m ? Date.UTC(+m[1], +m[2] - 1, +m[3], +m[4], +m[5], +(m[6] || 0)) - JST_MS : NaN;
  }

  return { UNKNOWN_MS: UNKNOWN_MS, FLAG_CAM: FLAG_CAM, FLAG_PC: FLAG_PC, FLAG_REC: FLAG_REC, effDur: effDur, endOf: endOf, covering: covering, gapInfo: gapInfo, backTarget: backTarget, nextAfter: nextAfter,
    following: following, visible: visible, segments: segments, offsetSec: offsetSec, syncAction: syncAction, RATES: RATES, normRate: normRate, nextRate: nextRate, preloadLead: preloadLead, tickStep: tickStep,
    fmtClock: fmtClock, fmtDate: fmtDate, fmtFull: fmtFull, fmtDur: fmtDur, fmtBytes: fmtBytes,
    isMidnight: isMidnight, fmtDay: fmtDay, ticks: ticks, toInput: toInput, fromInput: fromInput };
}));
