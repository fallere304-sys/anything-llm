// Node unit tests for the pure timeline helpers: node e2e/timeline.test.js
const assert = require('assert');
const T = require('../internal/web/static/timeline.js');
let n = 0;
function t(name, f) { f(); n++; console.log('ok -', name); }

const mk = (start, dur, flags = 1) => [start, dur, flags, 'n' + start, 100];
const list = [mk(0, 10000), mk(10000, 10000), mk(30000, 5000), mk(40000, -1)];

t('covering finds the entry containing t', () => {
  assert.strictEqual(T.covering(list, 5000)[0], 0);
  assert.strictEqual(T.covering(list, 10000)[0], 10000); // boundary belongs to the next recording
  assert.strictEqual(T.covering(list, 19999)[0], 10000);
});
t('covering returns null in a gap (black screen)', () => {
  assert.strictEqual(T.covering(list, 25000), null);
  assert.strictEqual(T.covering(list, 36000), null);
  assert.strictEqual(T.covering(list, -5), null);
});
t('unknown duration still covers 60 s', () => {
  assert.strictEqual(T.covering(list, 40000 + 59000)[0], 40000);
  assert.strictEqual(T.covering(list, 40000 + 61000), null);
});
t('nextAfter and following', () => {
  assert.strictEqual(T.nextAfter(list, 20000)[0], 30000);
  assert.strictEqual(T.nextAfter(list, 40000), null);
  assert.deepStrictEqual(T.following(list, list[0], 2).map(e => e[0]), [10000, 30000]);
});
t('visible returns only entries overlapping the window', () => {
  assert.deepStrictEqual(T.visible(list, 12000, 31000).map(e => e[0]), [10000, 30000]);
  assert.deepStrictEqual(T.visible(list, 100000, 200000), []);
});
t('long recording that started before the window is visible', () => {
  const l = [mk(0, 3600000), mk(3600000, 1000)];
  assert.strictEqual(T.visible(l, 1800000, 1900000).length, 1);
});
t('segments merge thousands of entries into few pixel runs', () => {
  const big = [];
  for (let i = 0; i < 5000; i++) big.push(mk(i * 60000, 59000));
  const day = 86400000;
  const segs = T.segments(big, 0, 7 * day, 1000);
  assert.ok(segs.length <= 1000, 'segments ' + segs.length);
  const t0 = process.hrtime.bigint();
  for (let k = 0; k < 100; k++) T.segments(big, 0, 7 * day, 1000);
  const ms = Number(process.hrtime.bigint() - t0) / 1e6 / 100;
  assert.ok(ms < 20, 'segments take ' + ms + ' ms');
  const hour = T.segments(big, 0, 3600000, 1000); // 1 s gaps are < 1 px: one bar
  assert.strictEqual(hour.length, 1);
  const few = T.segments(big, 0, 360000, 1000); // 6 min: gaps are visible
  assert.ok(few.length >= 5 && few.length <= 7, 'few ' + few.length);
});
t('segments keep flag changes apart', () => {
  const l = [mk(0, 1000, 1), mk(1000, 1000, 2)];
  assert.strictEqual(T.segments(l, 0, 2000, 200).length, 2);
});
t('syncAction: seek on big drift, rate on small, none when close', () => {
  assert.deepStrictEqual(T.syncAction(10, 10.02, true), { seek: null, rate: 1 });
  assert.strictEqual(T.syncAction(10, 12, true).seek, 12);
  const slow = T.syncAction(10.3, 10, true); // ahead: slow down
  assert.ok(slow.seek === null && slow.rate < 1);
  const fast = T.syncAction(9.7, 10, true); // behind: speed up
  assert.ok(fast.rate > 1);
  assert.strictEqual(T.syncAction(3, 10, false).seek, 10);
  assert.strictEqual(T.syncAction(10, 10.01, false).seek, null);
});
t('syncAction at higher speeds: tolerance and playbackRate scale with the speed', () => {
  assert.deepStrictEqual(T.syncAction(10, 10.3, true, 5), { seek: null, rate: 5 }); // 0.3 s of video at 5x is below 0.6 s
  assert.strictEqual(T.syncAction(10, 14, true, 5).seek, 14);
  assert.strictEqual(T.syncAction(10, 14, true, 5).rate, 5);
  const slow = T.syncAction(11, 10, true, 5); // ahead: slower than 5x, but near it
  assert.ok(slow.seek === null && slow.rate < 5 && slow.rate > 4);
  assert.ok(T.syncAction(10, 11.5, true, 10).rate > 10 && T.syncAction(10, 11.5, true, 10).rate <= 16);
  assert.deepStrictEqual(T.syncAction(10, 10, true, 7), { seek: null, rate: 1 }); // unknown speeds fall back to 1x
});
t('rates and look-ahead', () => {
  assert.deepStrictEqual(T.RATES, [1, 2, 3, 5, 10]);
  assert.strictEqual(T.nextRate(3, 1), 5); assert.strictEqual(T.nextRate(10, 1), 10); assert.strictEqual(T.nextRate(1, -1), 1);
  assert.strictEqual(T.preloadLead(1), 45000);
  assert.ok(T.preloadLead(10) >= 120000 && T.preloadLead(5) >= T.preloadLead(2));
});
t('backTarget: a step back into a gap lands near the end of the recording before it', () => {
  const a = [mk(0, 10000), mk(60000, 10000)], b = [mk(5000, 10000)];
  assert.strictEqual(T.backTarget([a, b], 62000, 10000), 62000); // inside a recording: unchanged
  assert.strictEqual(T.backTarget([a, b], 55000, 10000), 5000); // b ended last (15 s): 10 s before that
  assert.strictEqual(T.backTarget([a, []], 55000, 20000), 0); // never before that recording's start
  assert.strictEqual(T.backTarget([[mk(50000, 1000)], []], 1000, 10000), 1000); // nothing before: unchanged
});

t('gapInfo: covered by any camera means no gap; else the earliest next start', () => {
  const a = [mk(0, 10000), mk(100000, 10000)], b = [mk(5000, 20000), mk(60000, 5000)];
  assert.deepStrictEqual(T.gapInfo([a, b], 7000), { covered: true, next: null });
  assert.deepStrictEqual(T.gapInfo([a, b], 20000), { covered: true, next: null }); // only b covers: still no skip
  assert.deepStrictEqual(T.gapInfo([a, b], 30000), { covered: false, next: 60000 });
  assert.deepStrictEqual(T.gapInfo([a, b], 70000), { covered: false, next: 100000 });
  assert.deepStrictEqual(T.gapInfo([a, b], 120000), { covered: false, next: null }); // after the last recording
  assert.deepStrictEqual(T.gapInfo([[], []], 5), { covered: false, next: null });
  assert.deepStrictEqual(T.gapInfo([[mk(0, -1)]], 59000), { covered: true, next: null }); // unknown length counts as 60 s
});
t('tickStep gives readable spacing', () => {
  assert.strictEqual(T.tickStep(3600000, 1100), 600000);
  assert.strictEqual(T.tickStep(7 * 86400000, 1100), 86400000);
});
t('formatting', () => {
  assert.strictEqual(T.fmtDur(185000), '3分05秒');
  assert.strictEqual(T.fmtDur(-1), '長さ不明');
  assert.strictEqual(T.fmtBytes(18000000), '18.0 MB');
});
t('times are Japan time whatever the zone of the viewing device', () => {
  const x = Date.UTC(2026, 8, 28, 18, 12, 45); // 2026/09/29 03:12:45 in Japan
  assert.strictEqual(T.fmtClock(x, true), '03:12:45');
  assert.strictEqual(T.fmtFull(x), '2026/09/29（火） 03:12:45');
  assert.strictEqual(T.fmtDay(x), '9/29');
  assert.strictEqual(T.toInput(x), '2026-09-29T03:12:45');
  assert.strictEqual(T.fromInput('2026-09-29T03:12:45'), x);
  assert.strictEqual(T.fromInput('2026-09-29T03:12'), x - 45000);
  assert.ok(isNaN(T.fromInput('')));
});
t('axis ticks fall on the Japan clock', () => {
  const midnight = Date.UTC(2026, 8, 28, 15); // 9/29 00:00 in Japan
  assert.ok(T.isMidnight(midnight));
  assert.ok(!T.isMidnight(midnight + 3600000));
  assert.deepStrictEqual(T.ticks(midnight - 1000, midnight + 86400000, 86400000), [midnight]);
  assert.deepStrictEqual(T.ticks(midnight, midnight + 43200000, 21600000), [midnight, midnight + 21600000]);
});
console.log(n + ' tests passed');
