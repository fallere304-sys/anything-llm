// Browser checks (Playwright + Chromium). Usage:
//   Z4_MEDIA=<folder with clip1..3.webm> NODE_PATH=/opt/node22/lib/node_modules node e2e/run.js [scenario...]
const { chromium } = require('playwright');
const { execFileSync } = require('child_process');
const fs = require('fs');
const path = require('path');
const H = require('./harness');

const SHOTS = path.join(__dirname, 'shots');
fs.mkdirSync(SHOTS, { recursive: true });
let pass = 0, fail = 0;
function check(name, ok, detail) {
  if (ok) { pass++; console.log('  ok   ' + name); } else { fail++; console.log('  FAIL ' + name + (detail !== undefined ? '  -> ' + JSON.stringify(detail) : '')); }
}
const sleep = H.sleep;
async function waitFor(page, fn, arg, timeout = 15000) { await page.waitForFunction(fn, arg, { timeout }); }

async function shot(page, name, sel) {
  const p = path.join(SHOTS, name + '.png');
  if (sel) await page.locator(sel).screenshot({ path: p }); else await page.screenshot({ path: p });
  return p;
}
let utilPage = null; // mean and max brightness of a PNG, measured with a canvas in a spare page
async function brightness(p) {
  if (!utilPage) utilPage = await (await global.__browser.newContext()).newPage();
  const b64 = fs.readFileSync(p).toString('base64');
  return utilPage.evaluate(async (b64) => {
    const img = new Image(); img.src = 'data:image/png;base64,' + b64; await img.decode();
    const c = document.createElement('canvas'); c.width = img.width; c.height = img.height; const g = c.getContext('2d'); g.drawImage(img, 0, 0);
    const d = g.getImageData(0, 0, c.width, c.height).data; let sum = 0, max = 0;
    for (let i = 0; i < d.length; i += 4) { const v = 0.299 * d[i] + 0.587 * d[i + 1] + 0.114 * d[i + 2]; sum += v; if (v > max) max = v; }
    return [Math.round(sum / (d.length / 4) * 100) / 100, Math.round(max)];
  }, b64);
}

// geometry of the timeline canvas, the same constants as app.js
async function geom(page) {
  return page.evaluate(() => {
    const S = window.__z4, r = document.getElementById('tl').getBoundingClientRect(), W = document.getElementById('tlWrap').clientWidth;
    const gut = W < 600 ? 54 : 96;
    return { left: r.left, top: r.top, gut, plotW: Math.max(50, W - gut - 10), start: S.view.start, span: S.view.span, n: S.cams.length };
  });
}
const px = (g, t) => g.left + g.gut + (t - g.start) / g.span * g.plotW;
const py = (g, row) => g.top + 26 + row * 28 + 14;
async function pixelAt(page, t, row) { // color of the timeline canvas at time t in camera row
  const g = await geom(page);
  return page.evaluate(([x, y]) => { const c = document.getElementById('tl'); const d = c.getContext('2d').getImageData(Math.round(x * (c.width / c.clientWidth)), Math.round(y * (c.height / c.clientHeight)), 1, 1).data; return [d[0], d[1], d[2]]; }, [px(g, t) - g.left, py(g, row) - g.top]);
}
const setView = (page, start, span) => page.evaluate(([s, sp]) => { const S = window.__z4; S.followLive = false; S.view.start = s; S.view.span = sp; S.needDraw = true; }, [start, span]);
const state = (page) => page.evaluate(() => { const S = window.__z4; return { live: S.live, playing: S.playing, T: S.live ? Date.now() + S.skew : S.playing ? S.anchor.t + performance.now() - S.anchor.perf : S.anchor.t }; });
const playerInfo = (page, id) => page.evaluate((id) => {
  const p = window.__z4.players.get(id), v = p.v[p.active], S = window.__z4;
  const T = S.live ? 0 : S.playing ? S.anchor.t + (performance.now() - S.anchor.perf) * S.rate : S.anchor.t;
  const e = (S.tl[id] && S.tl[id].list.find((x) => x[3] === p.loaded[p.active])) || null;
  return { recStart: e ? e[0] : null, mode: p.mode, name: p.loaded[p.active], other: p.loaded[1 - p.active], cur: v.currentTime, paused: v.paused, vw: v.videoWidth, ready: v.readyState, hidden: v.hidden, imgHidden: p.img.hidden, imgW: p.img.naturalWidth, overlay: p.overlay.textContent, src: p.src.textContent, T, otherReady: p.v[1 - p.active].readyState, rate: v.playbackRate };
}, id);

async function chainStart(page) { // start time of the first recording of the 3-clip chain of camera 1 (about 12 min ago)
  return page.evaluate(() => { const l = window.__z4.tl.cam1.list.filter((e) => e[0] > Date.now() - 20 * 60000 && e[0] < Date.now() - 10 * 60000); return l.length ? l[0][0] : null; });
}

async function openPage(browser, url, vp) {
  const ctx = await browser.newContext({ viewport: vp || { width: 1500, height: 900 } });
  const page = await ctx.newPage();
  page.on('pageerror', (e) => { fail++; console.log('  FAIL ページのエラー: ' + e.message); });
  await page.goto(url);
  return { ctx, page };
}

// ------------------------------------------------------------------------------------------------
async function scenarioMain(browser) {
  console.log('== 基本画面（3台・アーカイブなし）');
  const env = await H.start({ cameras: 3 });
  try {
    const { ctx, page } = await openPage(browser, env.url);
    await waitFor(page, () => document.querySelectorAll('.cam').length === 3 && ['cam1', 'cam2', 'cam3'].every((i) => window.__z4.tl[i] && window.__z4.tl[i].list.length > 0));
    await sleep(1500);
    // 1. three cameras side by side, names and states
    const boxes = await page.$$eval('.cam', (els) => els.map((e) => { const r = e.getBoundingClientRect(); return { x: r.x, y: r.y, w: r.width, h: r.height, text: e.querySelector('.camhead').innerText }; }));
    check('3台が横並び（同じ高さ・左から順）', boxes.length === 3 && boxes[0].x < boxes[1].x && boxes[1].x < boxes[2].x && Math.abs(boxes[0].y - boxes[2].y) < 2, boxes.map((b) => [b.x, b.y]));
    check('各映像にカメラ名と状態が出る', boxes[0].text.includes('玄関') && boxes[1].text.includes('リビング') && boxes[2].text.includes('庭') && boxes.every((b) => /監視中|録画中|確認中/.test(b.text)), boxes.map((b) => b.text));
    check('接続状態（接続中）と電池が出る', boxes.every((b) => b.text.includes('接続中') && b.text.includes('電池')), boxes[0].text);
    check('録画一覧（ul/li/table）が存在しない', (await page.$$('ul, ol, li, table')).length === 0);
    const tlBelow = await page.evaluate(() => document.getElementById('tl').getBoundingClientRect().top > document.querySelector('.cam').getBoundingClientRect().bottom);
    check('タイムラインが映像の下にある', tlBelow);
    // 2. starts live: live pictures moving
    let st = await state(page);
    check('起動直後はライブ', st.live);
    await waitFor(page, () => [...window.__z4.players.values()].every((p) => p.img.naturalWidth > 0));
    const moving = await page.evaluate(async () => {
      const grab = (img) => { const c = document.createElement('canvas'); c.width = 320; c.height = 240; const g = c.getContext('2d'); g.drawImage(img, 0, 0, 320, 240); return g.getImageData(0, 100, 320, 40).data; };
      const img = window.__z4.players.get('cam1').img; const a = grab(img); await new Promise((r) => setTimeout(r, 700)); const b = grab(img);
      let diff = 0; for (let i = 0; i < a.length; i += 4) diff += Math.abs(a[i] - b[i]); return diff;
    });
    check('ライブ映像が動いている（MJPEG）', moving > 1000, moving);
    check('ライブ中の各カメラのストリームは1本', (await Promise.all([1, 2, 3].map((i) => env.ctl('streams/' + i)))).every((s) => s === '1'));
    await shot(page, '01-live');

    // 3. jump to the chain, check bars at the right place, colors per camera
    const t0 = await chainStart(page);
    check('索引から連続録画（カメラ1）が見つかる', t0 !== null);
    await setView(page, t0 - 5 * 60000, 12 * 60000);
    await sleep(300);
    const bar1 = await pixelAt(page, t0 + 15000, 0), bar2 = await pixelAt(page, t0 + 12000, 1), none3 = await pixelAt(page, t0 + 15000, 2), bar1gap = await pixelAt(page, t0 - 120000, 0);
    const bg = [0x20, 0x20, 0x23];
    const isBg = (c) => Math.abs(c[0] - 0x20) < 6 && Math.abs(c[1] - 0x20) < 6 && Math.abs(c[2] - 0x23) < 6 || Math.abs(c[0] - 0x1b) < 6 && Math.abs(c[1] - 0x1b) < 6 && Math.abs(c[2] - 0x1d) < 6;
    check('録画のある時間帯にバーが描かれる（カメラ1・2）', !isBg(bar1) && !isBg(bar2), [bar1, bar2]);
    check('録画のない時間・カメラはバーなし', isBg(none3) && isBg(bar1gap), [none3, bar1gap]);
    check('カメラごとに色が違う', bar1.join() !== bar2.join(), [bar1, bar2]);
    await page.mouse.move(px(await geom(page), t0 + 20000), py(await geom(page), 0));
    await sleep(600);
    check('バーにマウスを載せると録画の情報が出る', await page.evaluate(() => !document.getElementById('tip').hidden && document.getElementById('tip').innerText.includes('長さ')));
    await shot(page, '02-timeline-hover');

    // 4. click on the timeline -> all three cameras change at once
    const g = await geom(page);
    await page.mouse.click(px(g, t0 + 7000), py(g, 1));
    await sleep(2500);
    st = await state(page);
    check('クリックで時刻が移動し、ライブから再生に変わる', !st.live && Math.abs(st.T - (t0 + 7000)) < 12000, { dT: st.T - (t0 + 7000) });
    const a1 = await playerInfo(page, 'cam1'), a2 = await playerInfo(page, 'cam2'), a3 = await playerInfo(page, 'cam3');
    check('同じ時刻に複数カメラの録画が同時に再生される', a1.mode === 'rec' && a2.mode === 'rec' && !a1.paused && !a2.paused && a1.vw > 0 && a2.vw > 0, { a1: [a1.mode, a1.paused, a1.vw], a2: [a2.mode, a2.paused, a2.vw] });
    const e1 = (a1.T - t0) / 1000, e2 = (a2.T - (t0 + 5000)) / 1000;
    check('各映像が時計と合っている（ずれ 1 秒以内）', Math.abs(a1.cur - e1) < 1 && Math.abs(a2.cur - e2) < 1, { d1: a1.cur - e1, d2: a2.cur - e2 });
    check('録画のないカメラは黒（映像・ライブ画像とも非表示）', a3.mode === 'black' && a3.imgHidden && a3.hidden);
    const s3 = await shot(page, '03-playback', '.cam[data-cam=cam3] .screen');
    const br = await brightness(s3);
    check('録画のないカメラの画面が真っ黒（画素の最大値が十分小さい）', br[1] < 140 && br[0] < 12, br);
    const s1 = await shot(page, '03b-cam1', '.cam[data-cam=cam1] .screen');
    check('再生中のカメラの画面は黒ではない', (await brightness(s1))[0] > 20, await brightness(s1));
    await shot(page, '03-playback-full');

    // 5. drift stays small while playing
    await sleep(3000);
    const b1 = await playerInfo(page, 'cam1'), b2 = await playerInfo(page, 'cam2');
    check('3 秒後も時計とのずれが小さい', b1.mode === 'rec' && b2.mode === 'rec' && Math.abs(b1.cur - (b1.T - b1.recStart) / 1000) < 1 && Math.abs(b2.cur - (b2.T - b2.recStart) / 1000) < 1, [b1.cur - (b1.T - b1.recStart) / 1000, b2.cur - (b2.T - b2.recStart) / 1000]);
    // 6. induced drift is corrected
    await page.evaluate(() => { const p = window.__z4.players.get('cam1'); p.v[p.active].currentTime += 4; });
    await sleep(1500);
    const c1 = await playerInfo(page, 'cam1');
    check('ずれを意図的に作っても補正される', Math.abs(c1.cur - (c1.T - c1.recStart) / 1000) < 1, c1.cur - (c1.T - c1.recStart) / 1000);

    // 7. continuous recordings are joined without waiting
    await page.evaluate((t) => { const S = window.__z4; S.live = false; S.playing = true; S.anchor = { t, perf: performance.now() }; S.needDraw = true; }, t0 + 5000);
    await sleep(800);
    const pre = await page.evaluate(async (t0) => {
      const S = window.__z4, p = S.players.get('cam1'); const out = []; const t1 = performance.now();
      while (performance.now() - t1 < 9000) {
        const v = p.v[p.active]; const T = S.anchor.t + performance.now() - S.anchor.perf;
        out.push({ T: T - t0, name: p.loaded[p.active], other: p.loaded[1 - p.active], cur: v.currentTime, ready: v.readyState, otherReady: p.v[1 - p.active].readyState, paused: v.paused });
        await new Promise((r) => setTimeout(r, 100));
      }
      return out;
    }, t0);
    const before = pre.filter((s) => s.T > 6000 && s.T < 9500), after = pre.filter((s) => s.T > 10500 && s.T < 13500);
    const first = pre[0].name, nextName = after.length ? after[0].name : null;
    check('次の録画に自動でつながる（再生中の録画名が切り替わる）', nextName && nextName !== first, [first, nextName]);
    check('切り替え前に次の録画が先読みされ、読み込み済み', before.some((s) => s.other === nextName && s.otherReady >= 2), before.slice(-3));
    let maxStall = 0, last = null;
    for (const s of pre) { if (last && s.T > 5000 && s.T < 15000 && s.name === last.name && Math.abs(s.cur - last.cur) < 0.001) { maxStall += 0.1; } last = s; }
    const gaps = pre.filter((s) => s.T > 9500 && s.T < 11500 && s.readyState !== undefined);
    check('切り替えで再生が止まらない（映像が進み続ける）', after.length > 5 && after[after.length - 1].cur > after[0].cur + 1.5 && pre.filter((s) => s.T > 9000 && s.T < 12000 && s.ready < 2).length === 0, pre.filter((s) => s.T > 9000 && s.T < 12000).map((s) => [s.T | 0, s.ready, s.cur.toFixed(2)]).slice(0, 12));
    void gaps; void maxStall;

    // 8. dragging the bar scrubs time
    await setView(page, t0 - 60000, 5 * 60000); await sleep(300);
    const g2 = await geom(page);
    await page.mouse.move(px(g2, t0 + 60000), py(g2, 0)); await page.mouse.down();
    await page.mouse.move(px(g2, t0 + 100000), py(g2, 0), { steps: 8 }); await page.mouse.move(px(g2, t0 + 140000), py(g2, 0), { steps: 8 });
    const during = await state(page);
    await page.mouse.up(); await sleep(400);
    const afterDrag = await state(page);
    check('バーをドラッグすると時刻が動く', Math.abs(during.T - (t0 + 140000)) < 5000 && Math.abs(afterDrag.T - (t0 + 140000)) < 8000, [(during.T - t0) / 1000, (afterDrag.T - t0) / 1000]);
    // 9. keyboard
    await page.keyboard.press('Space'); await sleep(200);
    const paused = await state(page);
    check('スペースキーで一時停止', paused.playing === false);
    const tp = paused.T; await page.keyboard.press('ArrowLeft'); await sleep(200);
    const left = await state(page);
    check('左キーで 10 秒戻る', Math.abs(left.T - (tp - 10000)) < 600, left.T - tp);
    await page.keyboard.press('ArrowRight'); await page.keyboard.press('Shift+ArrowRight'); await sleep(200);
    const right = await state(page);
    check('右キー・Shift+右キーで 10 秒・1 分進む', Math.abs(right.T - (left.T + 70000)) < 800, right.T - left.T);
    await page.keyboard.press('Space'); await sleep(200);
    check('スペースキーで再生に戻る', (await state(page)).playing === true);
    await shot(page, '04-after-keys');

    // 10. zoom buttons, wheel zoom and horizontal scroll
    for (const [label, span] of [['1時間', 3600000], ['6時間', 21600000], ['24時間', 86400000], ['7日', 604800000]]) {
      await page.click('button.zoom:has-text("' + label + '")'); await sleep(250);
      const sp = await page.evaluate(() => window.__z4.view.span), act = await page.$eval('button.zoom.active', (b) => b.textContent);
      check('表示範囲「' + label + '」', sp === span && act === label, [sp, act]);
    }
    await page.click('button.zoom:has-text("1時間")'); await sleep(250);
    const g3 = await geom(page); const sp0 = g3.span, st0 = g3.start;
    await page.mouse.move(px(g3, g3.start + g3.span / 2), py(g3, 0));
    await page.keyboard.down('Control'); await page.mouse.wheel(0, -300); await page.keyboard.up('Control'); await sleep(250);
    const sp1 = await page.evaluate(() => window.__z4.view.span);
    check('Ctrl＋ホイールで拡大', sp1 < sp0, [sp0, sp1]);
    await page.mouse.wheel(0, 200); await sleep(250);
    const st1 = await page.evaluate(() => window.__z4.view.start);
    check('ホイールで横スクロール', st1 !== (await geom(page)).start - 1 && Math.abs(st1 - st0) > 1000, [st0, st1]);
    await page.click('#btnPageL'); await sleep(200);
    check('◀ ボタンで表示範囲が左へ動く', (await page.evaluate(() => window.__z4.view.start)) < st1);

    // 11. back to live
    await page.click('#btnLive'); await sleep(1500);
    st = await state(page);
    const l1 = await playerInfo(page, 'cam1');
    check('ライブボタンでライブに戻り、ライブ画像が出る', st.live && l1.mode === 'live' && !l1.imgHidden && l1.imgW > 0 && l1.hidden, l1);
    check('ライブ中は再生ボタンが無効', await page.$eval('#btnPlay', (b) => b.disabled));
    await shot(page, '05-back-to-live');

    // 12. tab hidden -> camera released; shown -> resumes
    const hide = (v) => page.evaluate((v) => { Object.defineProperty(document, 'hidden', { configurable: true, get: () => v }); document.dispatchEvent(new Event('visibilitychange')); }, v);
    await hide(true); await sleep(2500);
    check('タブを隠すとカメラのストリームが止まる', (await Promise.all([1, 2, 3].map((i) => env.ctl('streams/' + i)))).every((s) => s === '0'));
    await hide(false); await sleep(2500);
    check('タブを戻すとストリームが再開する', (await Promise.all([1, 2, 3].map((i) => env.ctl('streams/' + i)))).every((s) => s === '1'));
    // two viewers still use one stream
    const second = await openPage(browser, env.url); await sleep(2500);
    check('2つのブラウザで見てもカメラへのストリームは1本', (await env.ctl('streams/1')) === '1', await env.ctl('streams/1'));
    await second.ctx.close();

    // 13. camera outage: status, timeline from the index, reconnect
    await env.ctl('down/2'); 
    await waitFor(page, () => document.querySelector('.cam[data-cam=cam2]').innerText.includes('不通'), null, 20000);
    const camText = await page.$eval('.cam[data-cam=cam2] .camhead', (e) => e.innerText);
    check('カメラが落ちると「不通」と最終確認時刻が出る', camText.includes('不通') && /最終確認 \d\d:\d\d:\d\d/.test(camText), camText);
    await page.click('button.zoom:has-text("1時間")');
    await setView(page, t0 - 5 * 60000, 12 * 60000); await sleep(400);
    const bar2down = await pixelAt(page, t0 + 12000, 1);
    check('不通中もタイムラインのバーは索引から描かれる', !isBg(bar2down), bar2down);
    const ov = await playerInfo(page, 'cam2');
    check('不通中のライブ画面に再接続の表示が出る', ov.overlay.includes('接続できません'), ov.overlay);
    const tops = await page.$$eval('.cam .screen', (els) => els.map((e) => Math.round(e.getBoundingClientRect().top)));
    check('不通の表示が出ても3台の映像の位置がそろったまま', tops[0] === tops[1] && tops[1] === tops[2], tops);
    await shot(page, '06-camera-down');
    await env.ctl('up/2');
    await waitFor(page, () => document.querySelector('.cam[data-cam=cam2] .camhead').innerText.includes('接続中'), null, 25000);
    check('カメラが戻ると自動で「接続中」に戻る', true);
    await waitFor(page, () => !/接続できません/.test(window.__z4.players.get('cam2').overlay.textContent), null, 20000);
    await sleep(1500);
    const rec = await playerInfo(page, 'cam2');
    check('ライブ映像も再接続して動き出す', rec.imgW > 0 && /ライブ/.test(rec.src) && !/接続/.test(rec.overlay), rec);

    // 14. monitoring toggle (relay of a change request)
    await page.click('.cam[data-cam=cam1] .camhead button'); await sleep(1500);
    check('監視のオフ操作がカメラに届く', (await page.$eval('.cam[data-cam=cam1] .camhead', (e) => e.innerText)).includes('監視オフ'));

    await ctx.close();
  } finally { env.stop(); }
}

async function scenarioBulk(browser) {
  console.log('== 一括削除（カメラ上／パソコン上／両方）');
  const env = await H.start({ cameras: 3, config: { archive: { enabled: true, keepDays: 30, maxGB: 5 } } });
  try {
    const { ctx, page } = await openPage(browser, env.url);
    await waitFor(page, () => window.__z4.tl.cam1 && window.__z4.tl.cam1.list.length > 0);
    // wait until the archive copied the finished recordings
    await waitFor(page, () => window.__z4.tl.cam1.list.filter((e) => e[2] & 2).length >= 5, null, 40000);
    await sleep(500);
    const t0 = await chainStart(page);
    await setView(page, t0 - 5 * 60000, 12 * 60000); await sleep(400);
    const both = await pixelAt(page, t0 + 15000, 0);
    // the camera forgets one recording (its own clean-up): the PC copy keeps it on the timeline
    const names = (await env.ctl('names/1')).split('\n');
    const victim = names.find((n) => n.startsWith(new Date(t0 + 20000 + 9 * 3600000).toISOString().slice(0, 19).replace(/[-:]/g, '').replace('T', '_')));
    await env.ctl('remove/1/' + victim);
    await waitFor(page, (n) => window.__z4.tl.cam1.list.some((e) => e[3] === n && e[2] === 2), victim, 20000);
    const hits0 = Number(await env.ctl('hits/1'));
    const pcOnly = await pixelAt(page, t0 + 25000, 0);
    check('カメラ側で消えた録画がタイムラインに残る（パソコンに保存済みの表示）', pcOnly.join() !== both.join(), [pcOnly, both]);
    // hatch pattern: two different pixel colors across a few columns
    const g = await geom(page);
    const cols = new Set();
    for (let dx = 0; dx < 8; dx++) cols.add((await pixelAt(page, t0 + 21000 + dx * (g.span / g.plotW), 0)).join());
    check('パソコンのみの録画は斜線の模様で区別できる', cols.size >= 2, [...cols]);
    await shot(page, '07-archive-timeline');
    await page.mouse.click(px(g, t0 + 25000), py(g, 0)); await sleep(2500);
    const info = await playerInfo(page, 'cam1');
    check('カメラから消えた録画をパソコンの保存分から再生できる', info.mode === 'rec' && info.vw > 0 && !info.paused && /パソコンに保存済み/.test(info.src), info);
    check('その再生でカメラには取りに行かない', Number(await env.ctl('hits/1')) === hits0, [hits0, await env.ctl('hits/1')]);
    await shot(page, '08-playing-from-archive', '.cam[data-cam=cam1]');

    // bulk: select range with the mouse over the chain, open dialog
    await page.click('#btnSelect');
    await page.mouse.move(px(g, t0 - 10000), py(g, 1)); await page.mouse.down(); await page.mouse.move(px(g, t0 + 40000), py(g, 1), { steps: 10 }); await page.mouse.up();
    check('タイムラインで範囲を選べる', await page.evaluate(() => !!window.__z4.sel && window.__z4.sel.b > window.__z4.sel.a));
    await page.click('#btnBulk'); await sleep(300);
    const fromV = await page.$eval('#dlgBulk input[type=datetime-local]', (i) => i.value);
    check('一括削除の画面に選んだ範囲が入る', !!fromV);
    await page.evaluate(() => { document.querySelectorAll('#dlgBulk input[type=checkbox]').forEach((c, i) => { c.checked = i === 0; c.dispatchEvent(new Event('change')); }); });
    await page.click('#dlgBulk button:has-text("対象を確認")'); await sleep(600);
    const sum = await page.$eval('#dlgBulk .sum', (e) => e.innerText);
    check('対象の件数と容量が出る', /対象\s*\d+ 件/.test(sum) && /MB|kB/.test(sum), sum);
    check('確認のチェックを入れるまで「削除する」は押せない', await page.$eval('#dlgBulk button.danger', (b) => b.disabled));
    await shot(page, '09-bulk-preview');
    // scope: PC only, camera 1 -> only archived copies go; camera stays
    await page.evaluate(() => { document.querySelector('#dlgBulk input[value=pc]').click(); });
    await page.click('#dlgBulk button:has-text("対象を確認")'); await sleep(600);
    await page.check('#dlgBulk label.check:has-text("確認しました") input'); 
    const camBefore = (await env.ctl('names/1')).split('\n').length;
    await page.click('#dlgBulk button.danger'); await sleep(2500);
    const camAfter = (await env.ctl('names/1')).split('\n').length;
    check('「パソコンに保存した録画」だけ削除してもカメラの録画は残る', camAfter === camBefore, [camBefore, camAfter]);
    const left = await page.evaluate(() => window.__z4.tl.cam1.list.filter((e) => e[2] & 2).length);
    check('パソコンの保存分が減り、カメラ上のものだけが表示に残る', left < 5 + 1, left);
    // both: camera 1 + camera 2, whole day
    await page.click('#btnSelect'); // leave select mode
    await page.click('#btnBulk'); await sleep(300);
    await page.$eval('#dlgBulk input[type=datetime-local]', (i) => { i.value = i.value.slice(0, 10) + 'T00:00:00'; i.dispatchEvent(new Event('change')); });
    await page.evaluate(() => { document.querySelector('#dlgBulk input[value=both]').click(); document.querySelectorAll('#dlgBulk input[type=checkbox]').forEach((c, i) => { c.checked = i < 2; }); });
    await page.click('#dlgBulk button:has-text("対象を確認")'); await sleep(600);
    const sum2 = await page.$eval('#dlgBulk .sum', (e) => e.innerText);
    await page.check('#dlgBulk label.check:has-text("確認しました") input');
    await page.click('#dlgBulk button.danger'); await sleep(3000);
    const n1 = (await env.ctl('names/1')).split('\n').filter(Boolean).length, n2 = (await env.ctl('names/2')).split('\n').filter(Boolean).length, n3 = (await env.ctl('names/3')).split('\n').filter(Boolean).length;
    check('「両方」で選んだカメラの録画が消え、選ばなかったカメラは残る', n2 === 0 && n3 === 1 && n1 <= 1, [n1, n2, n3, sum2]);
    check('消したあとのタイムラインから両カメラの録画が消える', await page.evaluate(() => window.__z4.tl.cam2.list.length === 0), null);
    await ctx.close();
  } finally { env.stop(); }
}

async function scenarioScale(browser) {
  console.log('== 大量の録画（数千件）でも軽い');
  const env = await H.start({ cameras: 3, many: 4000 });
  try {
    const { ctx, page } = await openPage(browser, env.url);
    await waitFor(page, () => window.__z4.tl.cam1 && window.__z4.tl.cam1.list.length > 0);
    await page.click('button.zoom:has-text("7日")');
    await waitFor(page, () => window.__z4.tl.cam1.list.length > 3000, null, 30000); await sleep(800);
    const n = await page.evaluate(() => window.__z4.tl.cam1.list.length);
    const perf = await page.evaluate(async () => {
      const S = window.__z4; const times = []; let last = performance.now();
      await new Promise((res) => { let k = 0; const f = () => { S.needDraw = true; const n = performance.now(); times.push(n - last); last = n; if (++k < 60) requestAnimationFrame(f); else res(); }; requestAnimationFrame(f); });
      times.shift(); return { avg: times.reduce((a, b) => a + b, 0) / times.length, max: Math.max(...times) };
    });
    check('インデックス ' + n + ' 件を7日表示で描画しても 1 コマ 30ms 以内', n > 3000 && perf.avg < 30, { n, ...perf });
    await shot(page, '10-scale-7days');
    await ctx.close();
  } finally { env.stop(); }
}

async function scenarioFirstRunAndLogin(browser) {
  console.log('== 初回設定とログイン');
  let env = await H.start({ cameras: 3, empty: true });
  try {
    const { ctx, page } = await openPage(browser, env.url);
    await waitFor(page, () => document.getElementById('dlgSettings').open);
    check('初回は設定画面が自動で開く', true);
    await shot(page, '11-first-run');
    const rows = page.locator('#dlgSettings .row').first();
    await page.fill('#dlgSettings input[placeholder^="名前"]', '玄関');
    await page.fill('#dlgSettings input[placeholder^="192"]', '127.0.0.1:18081');
    await page.click('#dlgSettings button:has-text("接続テスト")'); await sleep(1200);
    const res = await page.$eval('#dlgSettings .camrow, #dlgSettings .row span.ok', (e) => e.textContent).catch(() => '');
    check('接続テストで「接続できました」と出る', /接続できました/.test(res), res);
    void rows;
    await page.click('#dlgSettings button:has-text("保存")'); await sleep(1500);
    await waitFor(page, () => document.querySelectorAll('.cam[data-cam]').length === 1);
    check('保存するとカメラが画面に出る', true);
    // settings round trip: external settings never echo the secrets back
    await page.click('#btnSettings'); await sleep(500);
    await page.check('#dlgSettings label.check:has-text("外出先から") input');
    await page.fill('#dlgSettings input[placeholder="example.duckdns.org"]', 'example.duckdns.org');
    await page.fill('#dlgSettings input[placeholder="DuckDNS のトークン"]', 'dummy-token-for-test');
    await page.fill('#dlgSettings input[placeholder="8文字以上"]', 'short');
    await page.click('#dlgSettings button:has-text("保存")'); await sleep(600);
    check('短いパスワードは保存できない（エラー表示）', (await page.$eval('#dlgSettings .err', (e) => e.textContent)).includes('8 文字'));
    await page.fill('#dlgSettings input[placeholder="8文字以上"]', 'password-for-test');
    await page.click('#dlgSettings button:has-text("保存")'); await sleep(900);
    const saved = fs.readFileSync(path.join(env.dir, 'config.json'), 'utf8');
    check('設定ファイルにパスワードは平文で入らない（ハッシュ）', !saved.includes('password-for-test') && saved.includes('$2a$'));
    await page.click('#btnSettings'); await sleep(500);
    const html = await page.$eval('#dlgSettings', (e) => e.innerHTML + [...e.querySelectorAll('input')].map((i) => i.value).join('|'));
    check('設定画面にトークンやハッシュは表示されない', !html.includes('dummy-token-for-test') && !html.includes('$2a$'));
    await shot(page, '12-settings');
    await ctx.close();
  } finally { env.stop(); }

  env = await H.start({ cameras: 3 });
  try {
    // password on the LAN too: the login screen (the password is set through the settings API)
    const post = (body) => fetch(env.url + 'api/settings', { method: 'POST', headers: { 'X-Z4-Action': 'x', 'Content-Type': 'application/json' }, body: JSON.stringify(body) });
    const cur = await (await fetch(env.url + 'api/settings')).json();
    const r = await post({ port: cur.port, pollSeconds: 5, cameraUtcOffsetMinutes: 540, lanPassword: true, cameras: cur.cameras,
      external: { enabled: false, port: 18443, newPassword: 'login-test-pw' }, archive: { enabled: false, keepDays: 30, maxGB: 5 }, cache: { maxMB: 256 } });
    check('LAN でもパスワードを求める設定を保存できる', r.status === 200, await r.text());
    const { ctx, page } = await openPage(browser, env.url);
    await waitFor(page, () => document.getElementById('dlgLogin').open);
    check('パスワードが必要なとき、ログイン画面が出る', true);
    await page.fill('#pw', 'wrong-pass'); await page.click('#btnLogin'); await sleep(600);
    check('間違えるとエラー表示', (await page.$eval('#loginErr', (e) => e.textContent)).includes('違います'));
    await shot(page, '13-login');
    await page.fill('#pw', 'login-test-pw'); await page.click('#btnLogin');
    await waitFor(page, () => document.querySelectorAll('.cam[data-cam]').length === 3);
    check('正しいパスワードでログインでき、映像が出る', true);
    await ctx.close();
  } finally { env.stop(); }
}

async function scenarioSpeed(browser) {
  console.log('== 再生速度（1・2・3・5・10倍）');
  const env = await H.start({ cameras: 3 });
  try {
    const { ctx, page } = await openPage(browser, env.url);
    await waitFor(page, () => document.querySelectorAll('.cam').length === 3 && ['cam1', 'cam2', 'cam3'].every((i) => window.__z4.tl[i] && window.__z4.tl[i].list.length > 0));
    await sleep(1000);
    const t0 = await chainStart(page);
    const labels = await page.$$eval('button.speed', (bs) => bs.map((b) => b.textContent));
    check('速度ボタン 1倍・2倍・3倍・5倍・10倍がある', labels.join() === '1倍,2倍,3倍,5倍,10倍', labels);
    const T = (p) => p.evaluate(() => { const S = window.__z4; return S.live ? Date.now() + S.skew : S.playing ? S.anchor.t + (performance.now() - S.anchor.perf) * S.rate : S.anchor.t; });
    const jump = async (t) => page.evaluate((t) => { const S = window.__z4; S.live = false; S.playing = true; S.followLive = false; S.anchor = { t, perf: performance.now() }; S.view.start = t - 120000; S.needDraw = true; }, t);
    // 5x via the button: the clock runs five times faster and every camera follows the same clock
    await page.click('button.speed[data-rate="5"]');
    check('ボタンで 5 倍になり、押したボタンが強調される', await page.evaluate(() => window.__z4.rate === 5 && document.querySelector('button.speed.active').textContent === '5倍'));
    await jump(t0 + 1000); await sleep(400);
    const ta = await T(page); await sleep(2000); const tb = await T(page);
    check('時計が約 5 倍で進む（2 秒で約 10 秒）', Math.abs((tb - ta) - 10000) < 1500, tb - ta);
    const a1 = await playerInfo(page, 'cam1'), a2 = await playerInfo(page, 'cam2');
    check('動画の再生速度が約 5 倍で、時計とのずれが小さい（カメラ1・2）', a1.mode === 'rec' && a2.mode === 'rec' && a1.rate > 4 && a1.rate < 6 && Math.abs(a1.cur - (a1.T - a1.recStart) / 1000) < 3 && Math.abs(a2.cur - (a2.T - (a2.recStart)) / 1000) < 3, { r1: a1.rate, d1: a1.cur - (a1.T - a1.recStart) / 1000, d2: a2.cur - (a2.T - a2.recStart) / 1000 });
    // across recording boundaries (10 s clips): after about 7 s of real time the chain has been crossed
    await sleep(2500);
    const names = await page.evaluate(() => { const p = window.__z4.players.get('cam1'); return [p.loaded[p.active], p.loaded[1 - p.active]]; });
    const c1 = await playerInfo(page, 'cam1'), c2 = await playerInfo(page, 'cam2');
    check('5 倍でも録画の切り替えを越えて再生が続く', c1.recStart !== a1.recStart && (c1.mode === 'rec' || c1.mode === 'black'), { before: a1.recStart, after: c1.recStart, names });
    check('切り替え後も 2 台が時計と合っている', [c1, c2].every((c) => c.mode !== 'rec' || Math.abs(c.cur - (c.T - c.recStart) / 1000) < 3), [c1.cur, (c1.T - c1.recStart) / 1000, c2.cur, (c2.T - c2.recStart) / 1000]);
    // keys [ ] step through the speeds; 10x
    await page.keyboard.press(']'); await sleep(100);
    check('] キーで 5 倍の次の 10 倍になる', await page.evaluate(() => window.__z4.rate) === 10);
    await page.keyboard.press(']'); check('10 倍より上には行かない', await page.evaluate(() => window.__z4.rate) === 10);
    await jump(t0 + 500); await sleep(300);
    const p0 = await T(page); await sleep(1500); const p1 = await T(page);
    check('10 倍で時計が約 10 倍', Math.abs((p1 - p0) - 15000) < 2500, p1 - p0);
    const d1 = await playerInfo(page, 'cam1');
    check('10 倍でも映像が再生されている', d1.mode === 'rec' && !d1.paused && d1.rate > 8, [d1.mode, d1.paused, d1.rate]);
    for (let i = 0; i < 4; i++) await page.keyboard.press('[');
    check('[ キーで 5 倍・3 倍・2 倍・1 倍へ戻る', await page.evaluate(() => window.__z4.rate) === 1);
    // changing the speed does not move the clock
    await jump(t0 + 4000); await sleep(200); const q0 = await T(page);
    await page.click('button.speed[data-rate="3"]'); const q1 = await T(page);
    check('速度を変えても時刻は飛ばない', Math.abs(q1 - q0) < 600, q1 - q0);
    check('一時停止中は時計が進まない', await (async () => { await page.keyboard.press('Space'); const x = await T(page); await sleep(600); return Math.abs(await T(page) - x) < 5; })());
    await shot(page, '15-speed');
    await ctx.close();
  } finally { env.stop(); }
}

async function scenarioSkip(browser) {
  console.log('== 録画のない時間の自動スキップ');
  const env = await H.start({ cameras: 3 });
  try {
    const { ctx, page } = await openPage(browser, env.url);
    await waitFor(page, () => document.querySelectorAll('.cam').length === 3 && ['cam1', 'cam2', 'cam3'].every((i) => window.__z4.tl[i] && window.__z4.tl[i].list.length > 0));
    await sleep(1000);
    const t0 = await chainStart(page);
    // the recording of camera 1 five minutes ago: the next start after the chain (the others are older or 2 h+ back)
    const R = await page.evaluate((t0) => { const l = window.__z4.tl.cam1.list.filter((e) => e[0] > t0 + 60000 && e[0] > Date.now() - 20 * 60000); return l.length ? l[0][0] : null; }, t0);
    check('試験用の録画（連続録画の後・5分前）が索引にある', R !== null && R > t0 + 120000, [t0, R]);
    const T = (p) => p.evaluate(() => { const S = window.__z4; return S.live ? Date.now() + S.skew : S.playing ? S.anchor.t + (performance.now() - S.anchor.perf) * S.rate : S.anchor.t; });
    const jump = (t) => page.evaluate((t) => { const S = window.__z4; S.live = false; S.playing = true; S.followLive = false; S.anchor = { t, perf: performance.now() }; S.view.start = t - 120000; S.needDraw = true; }, t);
    check('「空白をスキップ」は標準でオン', await page.$eval('#skipGaps', (e) => e.checked));
    // 1) playing across the end of the chain jumps to the next recording start (at 5x)
    await page.click('button.speed[data-rate="5"]');
    await jump(t0 + 18000); await sleep(3500);
    let x = await T(page);
    check('連続録画の終わりを越えると、次の録画の始まりへ時刻が飛ぶ（5倍）', x >= R && x < R + 25000, { dT: x - R });
    const info = await playerInfo(page, 'cam1');
    check('飛んだ先でカメラ1の録画が再生されている', info.mode === 'rec' && info.recStart === R, [info.mode, info.recStart - R]);
    // 2) after the last recording: back to the live picture
    await jump(R + 4000); await sleep(4500);
    check('最後の録画の後はライブに戻る', await page.evaluate(() => window.__z4.live));
    // 3) one camera still has a recording: nothing is skipped (cam1 chain 0-30 s, cam2 5-25 s; cam3 black)
    await page.click('button.speed[data-rate="1"]');
    await jump(t0 + 3000); await sleep(2500);
    x = await T(page);
    check('1台でも録画があれば飛ばない（黒のカメラがあっても通常再生）', x > t0 + 3000 + 1500 && x < t0 + 3000 + 4500, x - t0);
    // 4) a place put by hand in a gap stays black
    const g = await geom(page);
    await setView(page, t0 + 40000 - 120000, 6 * 60000); await sleep(300);
    const g2 = await geom(page); const tGap = t0 + 90000;
    await page.mouse.click(px(g2, tGap), py(g2, 0)); await sleep(1800);
    x = await T(page); const bl = await playerInfo(page, 'cam1');
    check('手でタイムラインの空白に置いたときは飛ばず、黒のまま', x > tGap - 3000 && x < tGap + 4500 && bl.mode === 'black', [x - tGap, bl.mode]);
    // 5) switched off: the clock runs through the gap
    await page.click('#skipGaps'); await page.click('button.speed[data-rate="10"]');
    check('オフにすると localStorage に残る', await page.evaluate(() => localStorage.getItem('z4.skipGaps')) === '0');
    await jump(t0 + 18000); await sleep(2500);
    x = await T(page);
    check('オフのときは空白を普通に進む（まだ次の録画に着かない）', x > t0 + 30000 && x < R - 60000, [(x - t0) / 1000]);
    await page.reload(); await waitFor(page, () => window.__z4 && document.querySelectorAll('.cam').length === 3);
    check('再読み込み後も「オフ」が保たれる', await page.$eval('#skipGaps', (e) => !e.checked));
    await shot(page, '16-skip'); void g;
    await ctx.close();
  } finally { env.stop(); }
}

async function scenarioPin(browser) {
  console.log('== 監視の切り替えにカメラの暗証番号が必要なとき');
  const env = await H.start({ cameras: 3 });
  try {
    const { ctx, page } = await openPage(browser, env.url);
    await waitFor(page, () => document.querySelectorAll('.cam').length === 3 && window.__z4.cams.every((c) => c.conn === 'ok'));
    await env.ctl('pin/1/2468');
    const btn = '.cam[data-cam=cam1] .camhead button';
    await page.click(btn);
    await waitFor(page, () => !!document.querySelector('#dlgPin[open]'));
    check('暗証番号が必要なカメラでは、入力の画面が出る', true);
    await page.fill('#dlgPin input', '1111'); await page.click('#dlgPin button.primary');
    await waitFor(page, () => /違います/.test((document.querySelector('#dlgPin .err') || {}).textContent || ''));
    check('間違えると「違います」と出て、もう一度入力できる', true);
    await page.fill('#dlgPin input', '2468'); await page.click('#dlgPin button.primary');
    await waitFor(page, () => !document.querySelector('#dlgPin') && /監視オフ/.test(document.querySelector('.cam[data-cam=cam1] .camhead').innerText), null, 8000);
    check('正しい暗証番号で再送され、監視がオフになる', true);
    const leaks = await page.evaluate(() => JSON.stringify([localStorage, sessionStorage, location.href, document.cookie, window.__z4.info]).includes('2468') || JSON.stringify(Object.keys(window.__z4)).includes('pin'));
    check('暗証番号がブラウザの保存領域・URL・画面の状態に残らない', !leaks);
    // cancel does nothing
    await page.click(btn); await waitFor(page, () => !!document.querySelector('#dlgPin[open]'));
    await page.click('#dlgPin button:has-text("キャンセル")');
    check('キャンセルすると何も送らない', !(await page.$('#dlgPin')) && (await env.ctl('pintries/1')) === '2');
    // five wrong tries lock the camera: the screen says to wait 15 minutes
    for (let i = 0; i < 5; i++) {
      const open = await page.$('#dlgPin');
      if (!open) { await page.click(btn); await waitFor(page, () => !!document.querySelector('#dlgPin[open]') || /15分/.test(document.getElementById('toast').textContent)); }
      if (!(await page.$('#dlgPin'))) break;
      await page.fill('#dlgPin input', '0000'); await page.click('#dlgPin button.primary'); await sleep(400);
    }
    await waitFor(page, () => /15分後/.test(document.getElementById('toast').textContent), null, 8000);
    check('連続で間違えると「15分後に」と表示される', true);
    await shot(page, '17-pin-locked');
    await ctx.close();
  } finally { env.stop(); }
}

async function scenarioMobile(browser) {
  console.log('== スマホ（縦画面）');
  const env = await H.start({ cameras: 3 });
  try {
    const { ctx, page } = await openPage(browser, env.url, { width: 390, height: 844 });
    await waitFor(page, () => document.querySelectorAll('.cam').length === 3 && window.__z4.tl.cam1 && window.__z4.tl.cam1.list.length > 0);
    await sleep(1500);
    const lay = await page.evaluate(() => ({ boxes: [...document.querySelectorAll('.cam')].map((e) => { const r = e.getBoundingClientRect(); return [r.x, r.y, r.width]; }), sw: document.documentElement.scrollWidth, cw: document.documentElement.clientWidth }));
    check('縦画面では映像が縦に並ぶ', lay.boxes[0][0] === lay.boxes[1][0] && lay.boxes[1][1] > lay.boxes[0][1] && lay.boxes[0][2] > 300, lay.boxes);
    const hs = await page.$$eval('.cam .screen', (els) => els.map((e) => e.getBoundingClientRect().height));
    check('縦画面でも各映像に十分な高さがある', hs.every((v) => v > 150), hs);
    check('横にはみ出さない', lay.sw <= lay.cw + 1, [lay.sw, lay.cw]);
    await page.evaluate(() => window.scrollTo(0, 400)); await sleep(300);
    await page.screenshot({ path: path.join(SHOTS, '14-mobile.png'), fullPage: true });
    await ctx.close();
  } finally { env.stop(); }
}

(async () => {
  H.build();
  const only = process.argv.slice(2);
  const all = { main: scenarioMain, bulk: scenarioBulk, scale: scenarioScale, first: scenarioFirstRunAndLogin, speed: scenarioSpeed, skip: scenarioSkip, pin: scenarioPin, mobile: scenarioMobile };
  const browser = await chromium.launch({ args: ['--autoplay-policy=no-user-gesture-required'] });
  global.__browser = browser;
  for (const k of Object.keys(all)) if (!only.length || only.includes(k)) await all[k](browser);
  await browser.close();
  console.log('\n結果: ' + pass + ' 件成功 / ' + fail + ' 件失敗');
  process.exit(fail ? 1 : 0);
})().catch((e) => { console.error(e); process.exit(2); });
