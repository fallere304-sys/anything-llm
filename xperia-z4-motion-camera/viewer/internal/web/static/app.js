'use strict';
// Z4 Viewer screen. The index of recordings comes from the viewer program (not directly from the
// cameras), so the timeline is drawn at once even when a camera is slow or unreachable.
(function () {
  const T = window.Z4T;
  const $ = (id) => document.getElementById(id);
  const COLORS = ['#4f9dff', '#3ecf8e', '#ffb454', '#c792ea', '#ff6b81', '#5ad1d1', '#e6d84f', '#9ccc65'];
  const STATE_JA = { recording: '録画中', watching: '監視中', paused: '一時停止中', stopped: '停止中', cooling: '冷却中', starting: '起動中' };
  const AXIS_H = 26, ROW_H = 28, MIN_SPAN = 2 * 60000, MAX_SPAN = 31 * 86400000;

  // ---------- state ----------
  const S = window.__z4 = {
    cams: [], players: new Map(), tl: {}, version: 0, skew: 0, lan: true, info: null,
    live: true, playing: true, anchor: { t: Date.now(), perf: performance.now() },
    view: { start: Date.now() - 3 * 3600000, span: 6 * 3600000 }, followLive: true,
    rate: 1, skipGaps: loadSkipPref(), selectMode: false, sel: null, scrubbing: false, hidden: document.hidden, needDraw: true,
    prefAsked: new Map(), loadedRange: null, loading: false, dirty: false, paused: false,
  };
  // The screen may be served from a sub-path (the Android app serves it under /viewer/): all API calls are relative to it.
  const BASE = location.pathname.replace(/\/[^\/]*$/, '').replace(/\/$/, '');
  const now = () => Date.now() + S.skew;
  function loadSkipPref() { try { return localStorage.getItem('z4.skipGaps') !== '0'; } catch (e) { return true; } }

  function curT() {
    if (S.live) return now();
    if (S.playing) return S.anchor.t + (performance.now() - S.anchor.perf) * S.rate;
    return S.anchor.t;
  }
  function setT(t, opts) {
    opts = opts || {};
    S.anchor = { t: t, perf: performance.now() };
    S.live = !opts.notLive && t >= now() - 3000;
    if (S.live) S.playing = true;
    S.needDraw = true;
    ensureVisible(true);
    loadTimeline();
  }
  function goLive() { S.live = true; S.playing = true; S.followLive = true; S.needDraw = true; updateButtons(); }

  // ---------- helpers ----------
  function h(tag, attrs) {
    const el = document.createElement(tag);
    for (const k in (attrs || {})) {
      const v = attrs[k];
      if (k === 'class') el.className = v; else if (k === 'text') el.textContent = v;
      else if (k.startsWith('on')) el.addEventListener(k.slice(2), v);
      else if (v === true) el.setAttribute(k, ''); else if (v !== false && v != null) el.setAttribute(k, v);
    }
    for (let i = 2; i < arguments.length; i++) { const c = arguments[i]; if (c != null) el.append(c.nodeType ? c : document.createTextNode(c)); }
    return el;
  }
  let toastTimer;
  function toast(msg, err) {
    const t = $('toast'); t.textContent = msg; t.className = err ? 'err' : ''; t.hidden = false;
    clearTimeout(toastTimer); toastTimer = setTimeout(() => { t.hidden = true; }, err ? 7000 : 4000);
  }
  async function api(path, body, method) {
    const opt = { credentials: 'same-origin', headers: {} };
    if (body !== undefined || method === 'POST') {
      opt.method = 'POST'; opt.headers['X-Z4-Action'] = 'viewer'; opt.headers['Content-Type'] = 'application/json';
      opt.body = JSON.stringify(body || {});
    }
    const r = await fetch(BASE + path, opt);
    let data = null;
    try { data = await r.json(); } catch (e) { /* not JSON */ }
    const pinAnswer = data && typeof data.error === 'string' && data.error.indexOf('pin_') === 0; // a camera's PIN refusal is not a login problem
    if (r.status === 401 && path !== '/api/login' && !pinAnswer) { showLogin(); throw new Error('ログインが必要です'); }
    if (!r.ok) { const e = new Error((data && data.error) || ('エラー ' + r.status)); e.status = r.status; throw e; }
    return data;
  }

  // ---------- login ----------
  function showLogin() { const d = $('dlgLogin'); if (!d.open) { d.showModal(); $('pw').focus(); } }
  $('loginForm').addEventListener('submit', async (ev) => {
    ev.preventDefault(); $('loginErr').textContent = '';
    try { await api('/api/login', { password: $('pw').value }); $('pw').value = ''; $('dlgLogin').close(); start(); }
    catch (e) { $('loginErr').textContent = e.message; }
  });
  $('btnLogout').onclick = async () => { await api('/api/logout', {}).catch(() => {}); location.reload(); };

  // ---------- state polling ----------
  async function pollState() {
    let st;
    try { st = await api('/api/state'); } catch (e) { return; }
    S.skew = st.now - Date.now(); S.info = st; S.lan = st.lan;
    $('btnSettings').hidden = !st.lan && !st.settingsUrl;
    document.body.classList.toggle('nopc', !!(st.archive && st.archive.supported === false)); // the Android app keeps no copy of recordings
    $('btnLogout').hidden = (st.lan && !st.lanPassword) || st.platform === 'android'; // the app asks for its password with the browser's own dialog
    const sig = st.cameras.map((c) => c.id + '|' + c.name).join(',');
    if (sig !== S.sig) { S.sig = sig; S.cams = st.cameras; buildPlayers(); S.needDraw = true; loadTimeline(true); }
    else S.cams = st.cameras;
    updateCamHeads(); updateChips(st);
    if (st.version !== S.version) { S.version = st.version; loadTimeline(true); }
    if (st.firstRun && !S.firstRunShown && st.lan) { S.firstRunShown = true; openSettings(true); }
  }

  function updateChips(st) {
    const c = $('chips'); c.textContent = '';
    const chip = (t, cls, title) => c.append(h('span', { class: 'chip ' + (cls || ''), text: t, title: title || '' }));
    if (st.external.enabled) {
      let cls = 'on', txt = '外部公開 ' + st.external.domain + ':' + st.external.port;
      if (st.cert) { if (st.cert.mode !== 'letsencrypt') { cls = 'warn'; txt += '（証明書: 自己署名）'; } }
      chip(txt, cls, st.cert && st.cert.lastError ? st.cert.lastError : '');
    } else chip('外部公開 オフ');
    if (st.notice) chip(st.notice, 'warn');
    if (st.platform === 'android') { chip('索引 ' + st.indexed.total + '件'); return; }
    chip(st.archive.enabled ? 'パソコンに保存 オン（' + st.archive.count + '件 ' + T.fmtBytes(st.archive.bytes) + '）' : 'パソコンに保存 オフ', st.archive.enabled ? 'on' : '');
    chip('先読み ' + st.cache.count + '件 ' + T.fmtBytes(st.cache.bytes));
    chip('索引 ' + st.indexed.total + '件');
  }

  // ---------- timeline data ----------
  async function loadTimeline(force) {
    if (!S.cams.length) return;
    const v = S.view, t = curT();
    const need0 = Math.min(v.start - v.span * 0.25, t - 600000), need1 = Math.max(v.start + v.span * 1.25, t + 600000);
    const r = S.loadedRange;
    if (!force && r && r.from <= need0 && r.to >= need1 && r.cams === S.sig) return;
    if (S.loading) { S.dirty = true; return; }
    S.loading = true;
    const from = Math.floor(Math.min(v.start - v.span, t - 3600000)), to = Math.ceil(Math.max(v.start + 2 * v.span, t + 3600000, now() + 3600000));
    try {
      const d = await api('/api/timeline?from=' + from + '&to=' + to + '&cams=' + S.cams.map((c) => c.id).join(','));
      for (const id in d.cams) S.tl[id] = { list: d.cams[id] };
      S.loadedRange = { from, to, cams: S.sig };
      S.version = d.version; S.needDraw = true;
    } catch (e) { /* retried by the next poll */ }
    S.loading = false;
    if (S.dirty) { S.dirty = false; loadTimeline(); }
  }
  const listOf = (id) => (S.tl[id] && S.tl[id].list) || [];

  // ---------- camera boxes and players ----------
  function buildPlayers() {
    const box = $('cams'); box.textContent = '';
    for (const p of S.players.values()) releasePlayer(p);
    S.players.clear();
    if (!S.cams.length) {
      box.append(h('div', { class: 'cam' }, h('div', { class: 'camhead' }, 'カメラがまだ登録されていません。'),
        h('div', { style: 'padding:14px' }, S.lan ? h('button', { class: 'btn primary', text: '設定を開いてカメラを追加', onclick: () => openSettings(true) }) : '家の中から設定してください。')));
      return;
    }
    S.cams.forEach((c, i) => {
      const p = { id: c.id, color: COLORS[i % COLORS.length], active: 0, loaded: [null, null], ready: [false, false], err: [0, 0], mode: '', liveOn: false, rot: 0 };
      p.v = [0, 1].map((k) => {
        const v = h('video', { muted: true, playsinline: true, preload: 'auto', disablepictureinpicture: true });
        v.muted = true; v.playsInline = true; v.hidden = true;
        v.addEventListener('loadedmetadata', () => { p.ready[k] = true; });
        v.addEventListener('error', () => { p.err[k] = performance.now(); p.ready[k] = false; });
        return v;
      });
      p.img = h('img', { class: 'live', alt: '', hidden: true });
      p.img.addEventListener('error', () => { p.liveOn = false; p.liveRetry = performance.now(); });
      p.img.addEventListener('load', () => fitRotated(p));
      p.overlay = h('div', { class: 'overlay' });
      p.src = h('div', { class: 'src', hidden: true });
      p.screen = h('div', { class: 'screen' }, p.v[0], p.v[1], p.img, p.overlay, p.src);
      p.name = h('span', { class: 'name' });
      p.badge = h('span', { class: 'badge' }); p.conn = h('span', { class: 'badge' }); p.extra = h('span', { class: 'dim' });
      p.time = h('span', { class: 'badge off', text: '時刻未確認（ずれている可能性）', hidden: true });
      p.mon = h('button', { class: 'btn mini', onclick: () => toggleMonitoring(p) });
      p.box = h('div', { class: 'cam', 'data-cam': c.id }, h('div', { class: 'camhead' }, h('div', { class: 'line' }, p.name, p.badge, p.mon), h('div', { class: 'line' }, p.conn, p.time, p.extra)), p.screen);
      new ResizeObserver(() => fitRotated(p)).observe(p.screen);
      box.append(p.box); S.players.set(c.id, p);
    });
    updateCamHeads();
  }

  function releasePlayer(p) {
    p.v.forEach((v) => { v.pause(); v.removeAttribute('src'); v.load(); });
    p.img.removeAttribute('src');
  }

  function updateCamHeads() {
    for (const c of S.cams) {
      const p = S.players.get(c.id); if (!p) continue;
      p.name.textContent = c.name;
      const st = c.status || {};
      const mon = st.monitoring !== false;
      let label = STATE_JA[st.state] || (c.conn === 'unknown' ? '確認中' : (st.state || '状態不明'));
      let cls = 'badge';
      if (c.conn === 'down') { label = '状態不明'; }
      else if (st.state === 'recording') cls += ' rec'; else if (!mon || st.state === 'stopped' || st.state === 'paused') { cls += ' off'; if (!mon) label = '監視オフ'; }
      p.badge.className = cls; p.badge.textContent = label;
      if (c.conn === 'down') { p.conn.className = 'badge down'; p.conn.textContent = '不通（最終確認 ' + (c.lastOk ? T.fmtClock(c.lastOk, true) : 'まだありません') + '）'; p.conn.title = c.error || ''; }
      else if (c.conn === 'ok') { p.conn.className = 'badge ok'; p.conn.textContent = '接続中'; p.conn.title = '最終確認 ' + T.fmtClock(c.lastOk, true); }
      else { p.conn.className = 'badge'; p.conn.textContent = '確認中'; }
      const ex = [];
      if (st.battery != null) ex.push('電池 ' + st.battery + '%');
      if (st.tempC != null) ex.push(st.tempC + '℃');
      if (st.dailyRestart) ex.push('毎日の再起動 ' + T.fmtDay(st.dailyRestart) + ' ' + T.fmtClock(st.dailyRestart));
      if (st.offCancelled) ex.push('⚠ ' + T.fmtDay(st.offCancelled) + ' ' + T.fmtClock(st.offCancelled) + ' の起動で監視オフを解除');
      const stop = st.lastStop;
      if (stop) ex.push('｜前回の停止 ' + T.fmtDay(stop.at) + ' ' + T.fmtClock(stop.at) + '（' + stop.off + '） 人が切った？ ' + stop.who + '・' + stop.cause);
      p.extra.textContent = ex.join(' ');
      p.time.hidden = !(st.time && st.time.synced === false); // absent: a camera or viewer that does not report it
      p.mon.textContent = mon ? '監視をオフ' : '監視をオン'; p.mon.disabled = c.conn !== 'ok';
      p.rotation = Number(st.rotation) || 0; p.camName = c.name; p.camConn = c.conn; p.liveOk = c.liveConnected; p.lastOk = c.lastOk;
      fitRotated(p);
    }
  }

  // Asks for the camera's kiosk PIN. It lives only in this dialog's input and in the request that carries it:
  // never in storage, the URL or the screen state, and the field is cleared when the dialog closes.
  function askPin(camName, note) {
    return new Promise((resolve) => {
      const d = h('dialog', { id: 'dlgPin' });
      const input = h('input', { type: 'password', inputmode: 'numeric', autocomplete: 'off', 'aria-label': '暗証番号', placeholder: '暗証番号' });
      const done = (v) => { input.value = ''; d.close(); d.remove(); resolve(v); };
      d.append(h('h2', { text: '暗証番号が必要です' }), h('p', { text: camName + ' の監視を切り替えるには、カメラ側のキオスクの暗証番号が必要です。' }),
        note ? h('p', { class: 'err', text: note }) : null, input,
        h('div', { class: 'actions' }, h('button', { class: 'btn', type: 'button', text: 'キャンセル', onclick: () => done(null) }),
          h('button', { class: 'btn primary', type: 'button', text: '送信', onclick: () => done(input.value || null) })));
      input.addEventListener('keydown', (ev) => { if (ev.key === 'Enter') { ev.preventDefault(); done(input.value || null); } });
      d.addEventListener('cancel', () => done(null));
      document.body.append(d); d.showModal(); input.focus();
    });
  }

  async function toggleMonitoring(p) {
    const c = S.cams.find((x) => x.id === p.id); const on = !(c.status && c.status.monitoring !== false);
    let pin = null, note = '';
    for (let tries = 0; tries < 6; tries++) {
      try {
        await api('/api/cam/' + p.id + '/monitoring', pin ? { on, pin } : { on });
        toast(c.name + ': 監視を' + (on ? 'オン' : 'オフ') + 'にしました'); setTimeout(pollState, 600); return;
      } catch (e) {
        const code = e.message;
        if (e.status === 429 || code === 'pin_locked') { toast(c.name + ': 暗証番号の誤りが続いたため、15分後にもう一度お試しください', true); return; }
        if (e.status === 401 && (code === 'pin_required' || code === 'pin_wrong')) {
          note = code === 'pin_wrong' ? '暗証番号が違います。もう一度入力してください。' : '';
          pin = await askPin(c.name, note);
          if (pin === null) return;
          continue;
        }
        toast(e.message, true); return;
      } finally { /* the PIN variable is dropped with this call */ }
    }
  }

  // The live picture is rotated on this side (the camera's "rotation" setting) and fitted to the box.
  function fitRotated(p) {
    const img = p.img; if (!img.naturalWidth) return;
    const w = img.naturalWidth, hgt = img.naturalHeight, r = ((p.rotation || 0) % 360 + 360) % 360;
    const cw = p.screen.clientWidth, ch = p.screen.clientHeight; if (!cw || !ch) return;
    const sw = r % 180 ? hgt : w, sh = r % 180 ? w : hgt;
    const s = Math.min(cw / sw, ch / sh);
    img.style.width = w + 'px'; img.style.height = hgt + 'px';
    img.style.transform = 'translate(-50%,-50%) rotate(' + r + 'deg) scale(' + s + ')';
  }

  const recUrl = (id, name) => BASE + '/api/cam/' + encodeURIComponent(id) + '/rec/' + encodeURIComponent(name);

  function setSlot(p, k, rec) {
    if (p.loaded[k] === rec[3]) return;
    const v = p.v[k];
    p.loaded[k] = rec[3]; p.ready[k] = false; p.err[k] = 0;
    v.src = recUrl(p.id, rec[3]); v.load();
  }

  function setMode(p, mode) {
    if (p.mode === mode) return;
    const prev = p.mode; p.mode = mode;
    if (mode !== 'live' && prev === 'live') { p.img.removeAttribute('src'); p.liveOn = false; } // closing the picture releases the camera
    p.img.hidden = mode !== 'live';
    if (mode !== 'rec') p.v.forEach((v) => { v.pause(); v.hidden = true; });
  }

  function tickCam(p, t) {
    const list = listOf(p.id);
    const c = S.cams.find((x) => x.id === p.id) || {};
    if (S.hidden || S.paused) { setMode(p, 'idle'); p.overlay.textContent = ''; return; }
    let rec = S.live ? null : T.covering(list, t);
    let mode = S.live ? 'live' : rec ? ((rec[2] & T.FLAG_REC) ? 'live' : 'rec') : 'black';
    if (mode !== 'rec') rec = null;
    setMode(p, mode);
    p.overlay.className = 'overlay'; p.overlay.textContent = ''; p.src.hidden = false;
    if (mode === 'live') {
      if (!p.liveOn && (!p.liveRetry || performance.now() - p.liveRetry > 2000)) {
        p.img.src = BASE + '/api/cam/' + encodeURIComponent(p.id) + '/live?' + Math.floor(performance.now()); p.liveOn = true; p.liveRetry = 0;
      }
      if (c.conn === 'down') { p.overlay.className = 'overlay dark'; p.overlay.textContent = 'カメラに接続できません。再接続を続けています…'; }
      else if (!p.img.naturalWidth || (c.viewers > 0 && !c.liveConnected)) { p.overlay.className = 'overlay dark'; p.overlay.textContent = '映像を読み込み中…'; }
      p.src.textContent = S.live ? 'ライブ' : 'ライブ（録画中）'; p.src.className = 'src badge live';
      return;
    }
    if (mode === 'black') {
      p.src.hidden = true;
      p.overlay.textContent = c.conn === 'down' && !list.length ? 'カメラに接続できません' : '録画なし';
      p.overlay.style.opacity = '.35';
      return;
    }
    p.overlay.style.opacity = '';
    // recorded video: pick/prepare the two slots (the second one holds the next recording)
    const want = T.offsetSec(rec, t);
    let a = p.active;
    if (p.loaded[a] !== rec[3]) {
      const o = 1 - a;
      if (p.loaded[o] === rec[3]) { p.active = a = o; } else setSlot(p, a, rec);
    }
    const v = p.v[a], o = p.v[1 - a];
    v.hidden = false; v.classList.remove('standby'); o.hidden = false; o.classList.add('standby'); o.pause();
    if (p.err[a] && performance.now() - p.err[a] > 3000) { p.loaded[a] = null; setSlot(p, a, rec); }
    if (p.err[a]) { p.overlay.className = 'overlay dark'; p.overlay.textContent = '録画を読み込めません。再試行しています…'; }
    else if (v.readyState >= 1) {
      const act = T.syncAction(v.currentTime, want, S.playing && !S.scrubbing, S.rate);
      const ended = isFinite(v.duration) && want > v.duration + 0.05; // the recording is shorter than the clock says: hold the last frame
      if (act.seek != null && !v.seeking && !ended) { try { v.currentTime = Math.max(0, act.seek); } catch (e) { /* not seekable yet */ } }
      if (Math.abs(v.playbackRate - act.rate) > 0.001) v.playbackRate = act.rate;
      if (S.playing && !S.scrubbing && !ended) { if (v.paused) v.play().catch(() => {}); } else if (!v.paused) v.pause();
      if (v.readyState < 3 && S.playing && !v.paused && !v.seeking) { p.overlay.className = 'overlay'; p.overlay.textContent = '読み込み中…'; }
    }
    p.src.textContent = (rec[2] & T.FLAG_CAM) ? ((rec[2] & T.FLAG_PC) ? '録画（カメラ上・パソコンにも保存）' : '録画（カメラ上）') : '録画（パソコンに保存済み）';
    p.src.className = 'src badge' + ((rec[2] & T.FLAG_CAM) ? '' : ' pc');
    // read-ahead: when the end is near, the next recording is loaded into the other slot
    const nxt = T.nextAfter(list, rec[0]);
    if (nxt && !(nxt[2] & T.FLAG_REC) && nxt[0] - T.endOf(rec) < 60000 && T.endOf(rec) - t < T.preloadLead(S.rate)) setSlot(p, 1 - a, nxt);
  }

  // ---------- read-ahead requests to the viewer program ----------
  function prefetchTick() {
    if (S.live || S.hidden || (S.info && S.info.platform === 'android')) return; // the app keeps no read-ahead cache
    const t = curT(), tn = performance.now();
    for (const [k, v] of S.prefAsked) if (tn - v > 120000) S.prefAsked.delete(k);
    for (const p of S.players.values()) {
      const list = listOf(p.id); const cur = T.covering(list, t);
      const names = [];
      const base = cur ? cur : { 0: t };
      T.following(list, [base[0]], 4).forEach((e) => { if (!(e[2] & T.FLAG_PC) && !(e[2] & T.FLAG_REC) && !S.prefAsked.has(p.id + e[3])) names.push(e[3]); });
      if (cur && !(cur[2] & T.FLAG_PC) && !S.prefAsked.has(p.id + cur[3])) names.unshift(cur[3]);
      if (!names.length) continue;
      const use = names.slice(0, 3); use.forEach((n) => S.prefAsked.set(p.id + n, tn));
      api('/api/prefetch', { cam: p.id, names: use }).catch(() => {});
    }
  }

  // ---------- skipping empty stretches ----------
  // While playing, a stretch in which no camera has a recording is jumped over: the clock goes to the next
  // recording start (of any camera), also when the time was chosen by hand. After the last recording it
  // returns to the live picture. Paused or being dragged, the chosen time stays as it is.
  function autoSkip(t) {
    const lr = S.loadedRange;
    if (!S.skipGaps || !lr || lr.cams !== S.sig || S.loading || t < lr.from || t > lr.to || !S.cams.length) return;
    const g = T.gapInfo(S.cams.map((c) => listOf(c.id)), t);
    if (g.covered) return;
    if (g.next !== null && g.next < now() - 1500) setT(g.next, { notLive: true });
    else if (g.next === null) goLive();
  }
  const skipBox = $('skipGaps');
  skipBox.checked = S.skipGaps;
  skipBox.addEventListener('change', () => { S.skipGaps = skipBox.checked; try { localStorage.setItem('z4.skipGaps', S.skipGaps ? '1' : '0'); } catch (e) { /* storage blocked */ } });

  // ---------- master clock loop ----------
  function frame() {
    const t = curT();
    if (!S.live && S.playing && t >= now() - 1500) goLive();
    if (S.live && S.followLive) { S.view.start = now() - S.view.span * 0.85; S.needDraw = true; }
    else if ((S.playing || S.live) && !S.scrubbing && !S.panning) {
      // follow the playhead only when it runs out of the view; a view the user moved away stays put
      const inView = t >= S.view.start && t <= S.view.start + S.view.span;
      if (S.wasInView && !(t >= S.view.start + S.view.span * 0.03 && t <= S.view.start + S.view.span * 0.97)) ensureVisible(true);
      S.wasInView = inView;
    }
    if (!S.live && S.playing && !S.scrubbing) autoSkip(t);
    for (const p of S.players.values()) tickCam(p, t);
    const clk = T.fmtDate(t) + ' ';
    if (clk !== $('clockDate').textContent) $('clockDate').textContent = clk;
    $('clockTime').textContent = T.fmtClock(t, true);
    const mb = $('modeBadge'), txt = S.live ? 'ライブ' : S.playing ? '再生中' + (S.rate !== 1 ? ' ×' + S.rate : '') : '一時停止';
    if (mb.textContent !== txt) { mb.textContent = txt; mb.className = 'badge' + (S.live ? ' live' : ''); updateButtons(); }
    if (S.needDraw || (S.playing && performance.now() - (S.lastDraw || 0) > 200)) draw();
    requestAnimationFrame(frame);
  }

  function ensureVisible(center) {
    const t = curT(), v = S.view;
    if (S.live && S.followLive) return;
    if (center ? (t < v.start || t > v.start + v.span) : (t < v.start + v.span * 0.03 || t > v.start + v.span * 0.97)) {
      v.start = t - v.span * 0.5; S.needDraw = true; loadTimeline();
    }
  }

  function updateButtons() {
    $('btnPlay').textContent = S.playing ? '一時停止' : '再生';
    $('btnPlay').disabled = S.live;
    $('btnLive').classList.toggle('active', S.live);
    document.querySelectorAll('.zoom').forEach((b) => b.classList.toggle('active', Math.abs(Number(b.dataset.span) - S.view.span) < 1000));
    $('btnSelect').classList.toggle('active', S.selectMode);
    document.querySelectorAll('.speed').forEach((b) => b.classList.toggle('active', Number(b.dataset.rate) === S.rate));
  }

  // ---------- timeline canvas ----------
  const cv = $('tl'), ctx = cv.getContext('2d');
  const hatch = {};
  function hatchPattern(color) {
    if (hatch[color]) return hatch[color];
    const c = document.createElement('canvas'); c.width = c.height = 8; const g = c.getContext('2d');
    g.strokeStyle = color; g.lineWidth = 2.2; g.beginPath(); g.moveTo(-2, 10); g.lineTo(10, -2); g.moveTo(-2, 2); g.lineTo(2, -2); g.moveTo(6, 10); g.lineTo(10, 6); g.stroke();
    return (hatch[color] = ctx.createPattern(c, 'repeat'));
  }
  function geom() {
    const W = $('tlWrap').clientWidth, gut = W < 600 ? 54 : 96;
    return { W, gut, plotW: Math.max(50, W - gut - 10), H: AXIS_H + Math.max(1, S.cams.length) * ROW_H + 4 };
  }
  const xOf = (g, t) => g.gut + (t - S.view.start) / S.view.span * g.plotW;
  const tOf = (g, x) => S.view.start + (x - g.gut) / g.plotW * S.view.span;

  function draw() {
    S.needDraw = false; S.lastDraw = performance.now();
    const g = geom(), dpr = window.devicePixelRatio || 1;
    if (cv.width !== Math.round(g.W * dpr) || cv.height !== Math.round(g.H * dpr)) { cv.width = Math.round(g.W * dpr); cv.height = Math.round(g.H * dpr); cv.style.height = g.H + 'px'; }
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0); ctx.clearRect(0, 0, g.W, g.H);
    const a = S.view.start, b = a + S.view.span;
    // rows
    S.cams.forEach((c, i) => { ctx.fillStyle = i % 2 ? '#1b1b1d' : '#202023'; ctx.fillRect(0, AXIS_H + i * ROW_H, g.W, ROW_H); });
    // axis and grid
    const step = T.tickStep(S.view.span, g.plotW);
    ctx.font = '11px system-ui, sans-serif'; ctx.textBaseline = 'middle'; ctx.textAlign = 'center';
    for (const t of T.ticks(a, b, step)) {
      const x = xOf(g, t); if (x < g.gut - 1) continue;
      const midnight = T.isMidnight(t);
      ctx.strokeStyle = midnight ? '#5a5a66' : '#2c2c32'; ctx.beginPath(); ctx.moveTo(x + .5, AXIS_H - 6); ctx.lineTo(x + .5, g.H); ctx.stroke();
      ctx.fillStyle = midnight ? '#ffd27a' : '#9a9aa2';
      const label = step >= 86400000 || midnight ? T.fmtDay(t) : T.fmtClock(t, step < 60000);
      ctx.fillText(label, x, AXIS_H / 2 - 1);
    }
    // bars
    S.cams.forEach((c, i) => {
      const p = S.players.get(c.id), color = p ? p.color : COLORS[i % COLORS.length], y = AXIS_H + i * ROW_H;
      ctx.fillStyle = '#c8c8d0'; ctx.textAlign = 'left'; ctx.font = '12px system-ui, sans-serif';
      ctx.save(); ctx.beginPath(); ctx.rect(4, y, g.gut - 8, ROW_H); ctx.clip(); ctx.fillStyle = color; ctx.fillRect(4, y + 8, 4, 12); ctx.fillStyle = '#d8d8e0'; ctx.fillText(c.name, 12, y + ROW_H / 2); ctx.restore();
      const list = listOf(c.id);
      ctx.save(); ctx.beginPath(); ctx.rect(g.gut, y, g.plotW, ROW_H); ctx.clip();
      for (const s of T.segments(list, a, b, g.plotW)) {
        const x0 = g.gut + s[0], w = s[1] - s[0], by = y + 5, bh = ROW_H - 10;
        if (s[2] === 2) { ctx.fillStyle = hatchPattern(color); ctx.fillRect(x0, by, w, bh); ctx.strokeStyle = color; ctx.lineWidth = 1; ctx.strokeRect(x0 + .5, by + .5, Math.max(0, w - 1), bh - 1); }
        else { ctx.fillStyle = color; ctx.fillRect(x0, by, w, bh); if (s[2] === 3) { ctx.fillStyle = '#fff'; ctx.fillRect(x0, by + bh - 3, w, 3); } }
        if (s[4][2] & T.FLAG_REC) { ctx.fillStyle = '#ff5a5a'; ctx.fillRect(x0, by, Math.max(w, 3), bh); }
      }
      ctx.restore();
    });
    // "now" marker
    const nx = xOf(g, now());
    if (nx > g.gut && nx < g.gut + g.plotW) { ctx.strokeStyle = '#ff5a5a66'; ctx.setLineDash([3, 3]); ctx.beginPath(); ctx.moveTo(nx + .5, AXIS_H); ctx.lineTo(nx + .5, g.H); ctx.stroke(); ctx.setLineDash([]); }
    // selection
    if (S.sel) {
      const x0 = Math.max(g.gut, xOf(g, S.sel.a)), x1 = Math.min(g.gut + g.plotW, xOf(g, S.sel.b));
      if (x1 > x0) { ctx.fillStyle = 'rgba(255,90,90,.22)'; ctx.fillRect(x0, AXIS_H, x1 - x0, g.H - AXIS_H); ctx.strokeStyle = '#ff7a70'; ctx.strokeRect(x0 + .5, AXIS_H + .5, x1 - x0, g.H - AXIS_H - 1); }
    }
    // playhead
    const px = xOf(g, curT());
    if (px >= g.gut - 1 && px <= g.gut + g.plotW + 1) {
      ctx.strokeStyle = S.live ? '#ff5a5a' : '#fff'; ctx.lineWidth = 2; ctx.beginPath(); ctx.moveTo(px, 2); ctx.lineTo(px, g.H); ctx.stroke(); ctx.lineWidth = 1;
      ctx.fillStyle = ctx.strokeStyle; ctx.beginPath(); ctx.moveTo(px - 6, 0); ctx.lineTo(px + 6, 0); ctx.lineTo(px, 9); ctx.fill();
    }
    // left gutter cover over the scrolled axis labels
    updateButtons();
  }

  const rectOf = () => cv.getBoundingClientRect();
  function evXY(ev) { const r = rectOf(); return { x: ev.clientX - r.left, y: ev.clientY - r.top }; }
  let drag = null;
  cv.addEventListener('pointerdown', (ev) => {
    if (ev.button > 1) return;
    cv.setPointerCapture(ev.pointerId);
    const g = geom(), { x, y } = evXY(ev); hideTip();
    if (y < AXIS_H || ev.button === 1 || ev.shiftKey && !S.selectMode) { drag = { mode: 'pan', x0: x, start0: S.view.start }; S.panning = true; S.followLive = false; return; }
    if (S.selectMode) { const t0 = Math.round(tOf(g, x)); drag = { mode: 'select', t0 }; S.sel = { a: t0, b: t0 }; S.needDraw = true; return; }
    drag = { mode: 'scrub' }; S.scrubbing = true; S.wasPlaying = S.playing;
    setT(Math.min(tOf(g, x), now()), { notLive: false });
    if (S.live) { /* clicked at "now": stay live */ } else S.followLive = false;
  });
  cv.addEventListener('pointermove', (ev) => {
    const g = geom(), { x, y } = evXY(ev);
    if (!drag) { hover(x, y, g); return; }
    if (drag.mode === 'pan') { S.view.start = drag.start0 - (x - drag.x0) / g.plotW * S.view.span; S.needDraw = true; loadTimeline(); }
    else if (drag.mode === 'select') { const t = Math.round(tOf(g, x)); S.sel = { a: Math.min(drag.t0, t), b: Math.max(drag.t0, t) }; S.needDraw = true; }
    else { const t = Math.min(tOf(g, x), now()); S.live = false; S.anchor = { t, perf: performance.now() }; S.needDraw = true; ensureVisible(false); }
  });
  const endDrag = () => {
    if (!drag) return;
    if (drag.mode === 'scrub') { S.scrubbing = false; const t = S.anchor.t; setT(t, { notLive: t < now() - 3000 }); if (!S.live) S.playing = S.wasPlaying; }
    if (drag.mode === 'pan') S.panning = false;
    if (drag.mode === 'select') {
      if (S.sel && S.sel.b - S.sel.a < 1000) S.sel = null;
      else if (S.sel) toast('範囲を選びました（' + T.fmtFull(S.sel.a) + ' ～ ' + T.fmtFull(S.sel.b) + '）。「録画の一括削除」で対象を確認できます。');
    }
    drag = null; S.needDraw = true; updateButtons();
  };
  cv.addEventListener('pointerup', endDrag); cv.addEventListener('pointercancel', endDrag);
  cv.addEventListener('pointerleave', hideTip);
  cv.addEventListener('wheel', (ev) => {
    ev.preventDefault(); const g = geom(), { x } = evXY(ev);
    if (ev.ctrlKey || ev.metaKey) zoomAt(Math.exp(ev.deltaY * 0.002), tOf(g, x));
    else { S.followLive = false; S.view.start += (ev.deltaX || ev.deltaY) / g.plotW * S.view.span; S.needDraw = true; loadTimeline(); }
  }, { passive: false });

  function zoomAt(f, tc) {
    const v = S.view, span = Math.max(MIN_SPAN, Math.min(MAX_SPAN, v.span * f));
    v.start = tc - (tc - v.start) * (span / v.span); v.span = span; S.needDraw = true; loadTimeline();
  }
  document.querySelectorAll('.zoom').forEach((b) => b.addEventListener('click', () => {
    const span = Number(b.dataset.span), t = curT();
    S.view.span = span; S.followLive = S.live;
    S.view.start = S.live ? now() - span * 0.85 : t - span / 2; S.needDraw = true; loadTimeline();
  }));

  function hover(x, y, g) {
    const i = Math.floor((y - AXIS_H) / ROW_H);
    if (y < AXIS_H || i < 0 || i >= S.cams.length || x < g.gut || x > g.gut + g.plotW) { hideTip(); return; }
    const c = S.cams[i], t = tOf(g, x), tol = 4 / g.plotW * S.view.span;
    const list = listOf(c.id); let e = T.covering(list, t);
    if (!e) { const vis = T.visible(list, t - tol, t + tol); e = vis[0] || null; }
    if (!e) { hideTip(); return; }
    const tip = $('tip');
    if (tip.dataset.key !== c.id + e[3]) {
      tip.dataset.key = c.id + e[3]; tip.textContent = '';
      const where = (e[2] & 1) ? ((e[2] & 2) ? 'カメラ上・パソコンにも保存' : 'カメラ上のみ') : 'パソコンに保存済み（カメラからは削除済み）';
      const img = h('img', { alt: '' }); img.onerror = () => img.remove(); img.src = BASE + '/api/cam/' + c.id + '/thumb/' + encodeURIComponent(e[3]);
      tip.append(img, h('div', { text: c.name + '  ' + T.fmtFull(e[0]) }), h('div', { text: '長さ ' + T.fmtDur(e[1]) + '  ' + T.fmtBytes(e[4]) }), h('div', { text: where + ((e[2] & 4) ? '（録画中）' : '') }));
    }
    tip.hidden = false;
    const wr = $('tlWrap').getBoundingClientRect();
    tip.style.left = Math.min(x + 14, wr.width - 230) + 'px'; tip.style.top = (y + 14 > 120 ? y - tip.offsetHeight - 8 : y + 14) + 'px';
  }
  function hideTip() { $('tip').hidden = true; $('tip').dataset.key = ''; }
  new ResizeObserver(() => { S.needDraw = true; loadTimeline(); }).observe($('tlWrap'));

  // ---------- controls ----------
  $('btnPlay').onclick = () => togglePlay();
  function togglePlay() {
    if (S.live) return;
    const t = curT(); S.playing = !S.playing; S.anchor = { t, perf: performance.now() }; S.needDraw = true; updateButtons();
  }
  // Changing the speed re-anchors the clock so the picture does not jump.
  function setRate(r) {
    r = T.normRate(r); const t = curT(); S.rate = r; S.anchor = { t, perf: performance.now() }; S.needDraw = true; updateButtons();
  }
  document.querySelectorAll('.speed').forEach((b) => b.addEventListener('click', () => setRate(Number(b.dataset.rate))));
  function step(ms) {
    let t = Math.min(curT() + ms, now());
    if (ms < 0 && S.skipGaps) t = T.backTarget(S.cams.map((c) => listOf(c.id)), t, -ms);
    setT(t, { notLive: ms < 0 }); S.followLive = false;
  }
  $('btnBack').onclick = () => step(-10000); $('btnFwd').onclick = () => step(10000);
  $('btnLive').onclick = goLive;
  $('btnPageL').onclick = () => { S.followLive = false; S.view.start -= S.view.span * 0.6; S.needDraw = true; loadTimeline(); };
  $('btnPageR').onclick = () => { S.followLive = false; S.view.start += S.view.span * 0.6; S.needDraw = true; loadTimeline(); };
  $('btnJump').onclick = () => {
    const v = $('jump').value; if (!v) return;
    const t = T.fromInput(v); if (isNaN(t)) return;
    S.followLive = false; setT(Math.min(t, now()), { notLive: true }); S.playing = true; S.view.start = t - S.view.span / 2; loadTimeline(true);
  };
  $('btnSelect').onclick = () => { S.selectMode = !S.selectMode; if (!S.selectMode) S.sel = null; cv.style.cursor = S.selectMode ? 'col-resize' : 'crosshair'; S.needDraw = true; updateButtons(); };
  document.addEventListener('keydown', (ev) => {
    if (ev.target.closest && ev.target.closest('input,select,textarea,dialog')) return;
    if (ev.code === 'Space') { ev.preventDefault(); togglePlay(); }
    else if (ev.key === 'ArrowLeft') { ev.preventDefault(); step(ev.shiftKey ? -60000 : ev.ctrlKey ? -600000 : -10000); }
    else if (ev.key === 'ArrowRight') { ev.preventDefault(); step(ev.shiftKey ? 60000 : ev.ctrlKey ? 600000 : 10000); }
    else if (ev.key === 'l' || ev.key === 'L') goLive();
    else if (ev.key === '[') setRate(T.nextRate(S.rate, -1));
    else if (ev.key === ']') setRate(T.nextRate(S.rate, 1));
    else if (ev.key === 'Escape' && S.sel) { S.sel = null; S.needDraw = true; }
  });
  document.addEventListener('visibilitychange', () => { S.hidden = document.hidden; if (!S.hidden) { S.anchor = { t: curT(), perf: performance.now() }; pollState(); } });

  // ---------- settings ----------
  async function openSettings(first) {
    if (S.info && S.info.settingsUrl) { location.href = S.info.settingsUrl; return; } // the app has its own settings page
    let cfg;
    try { cfg = await api('/api/settings'); } catch (e) { toast(e.message, true); return; }
    const d = $('dlgSettings'); d.textContent = '';
    const camRows = h('div');
    const addCam = (c) => {
      const row = h('div', { class: 'row' });
      const name = h('input', { type: 'text', placeholder: '名前（例: 玄関）', value: c.name || '', 'aria-label': 'カメラの名前' });
      const host = h('input', { type: 'text', placeholder: '192.168.10.21:8080', value: c.host || '', 'aria-label': 'カメラのアドレス' });
      const res = h('span', { class: 'dim' });
      row.dataset.id = c.id || '';
      row.append(name, host, h('button', { class: 'btn', type: 'button', text: '接続テスト', onclick: async () => {
        res.textContent = '確認中…';
        try { const r = await api('/api/settings/test-camera', { host: host.value }); res.textContent = r.ok ? '接続できました（' + (STATE_JA[r.state] || r.state) + '）' : r.error; res.className = r.ok ? 'ok' : 'err'; }
        catch (e) { res.textContent = e.message; res.className = 'err'; }
      } }), h('button', { class: 'btn danger', type: 'button', text: '削除', onclick: () => row.remove() }), res);
      row._get = () => ({ id: row.dataset.id, name: name.value, host: host.value });
      camRows.append(row);
    };
    (cfg.cameras.length ? cfg.cameras : [{}]).forEach(addCam);
    const f = {};
    const num = (v, min, w) => h('input', { type: 'number', value: v, min: min, style: w ? 'width:' + w : null });
    const chk = (label, v) => { const i = h('input', { type: 'checkbox' }); i.checked = !!v; return [i, h('label', { class: 'check' }, i, label)]; };
    f.port = num(cfg.port, 1); f.poll = num(cfg.pollSeconds, 5); f.off = num(cfg.cameraUtcOffsetMinutes, -720);
    const [lanPw, lanPwL] = chk('家の中（LAN）からでもパスワードを求める', cfg.lanPassword);
    const [extOn, extOnL] = chk('外出先から見られるようにする（DuckDNS ＋ ルーターのポート転送）', cfg.external.enabled);
    f.domain = h('input', { type: 'text', value: cfg.external.domain, placeholder: 'example.duckdns.org' });
    f.token = h('input', { type: 'password', placeholder: cfg.external.tokenSet ? '（保存済み。変えるときだけ入力）' : 'DuckDNS のトークン', autocomplete: 'off' });
    f.extPort = num(cfg.external.port, 1); f.pw = h('input', { type: 'password', placeholder: cfg.external.passwordSet ? '（設定済み。変えるときだけ入力）' : '8文字以上', autocomplete: 'new-password' });
    f.ipurl = h('input', { type: 'text', value: cfg.external.ipCheckUrl, placeholder: '空欄なら IP 確認サービスを使いません' });
    const [arOn, arOnL] = chk('録画をこのパソコンに保存する（アーカイブ）', cfg.archive.enabled);
    f.arDir = h('input', { type: 'text', value: cfg.archive.dir }); f.arDays = num(cfg.archive.keepDays, 1); f.arGB = num(cfg.archive.maxGB, 1);
    f.cache = num(cfg.cache.maxMB, 32);
    const cert = cfg.cert ? h('p', { class: 'note', text: '証明書: ' + (cfg.cert.mode === 'letsencrypt' ? 'Let\'s Encrypt（期限 ' + T.fmtDate(Date.parse(cfg.cert.notAfter)) + '）' : '自己署名（Let\'s Encrypt の取得待ち）') + (cfg.cert.lastError ? ' ／ 直近のエラー: ' + cfg.cert.lastError : '') + (cfg.cert.ipError ? ' ／ DuckDNS: ' + cfg.cert.ipError : ''),
    }, h('button', { class: 'btn', type: 'button', style: 'margin-left:8px', text: '今すぐ再試行', onclick: () => api('/api/cert/retry', {}).then(() => toast('再試行を始めました')).catch((e) => toast(e.message, true)) })) : null;
    const err = h('p', { class: 'err' });
    const add = (parent, kids) => parent.append(...kids.filter((k) => k)); // append() would print null/false
    add(d, [h('h2', { text: first && cfg.firstRun ? 'はじめに: カメラを登録してください' : '設定' }),
      first && cfg.firstRun ? h('p', { class: 'note', text: 'カメラ（Android 端末の Z4 MotionCam）のアドレスを入力して「接続テスト」を押し、「保存」を押すとすぐに映像が見られます。ほかの項目は、あとから変えられます。' }) : null,
      h('h3', { text: 'カメラ' }), camRows, h('div', { class: 'row' }, h('button', { class: 'btn', type: 'button', text: '＋ カメラを追加', onclick: () => addCam({}) })),
      h('h3', { text: '基本' }), h('div', { class: 'row' }, 'このビューアのポート', f.port, '／ カメラの確認間隔(秒)', f.poll, '／ カメラの時差(分。日本は 540)', f.off), lanPwL,
      h('h3', { text: '外出先から見る（外部公開）' }), extOnL,
      h('label', { text: 'DuckDNS のドメイン' }), f.domain, h('label', { text: 'DuckDNS のトークン（設定ファイルにだけ保存され、画面には出ません）' }), f.token,
      h('label', { text: '外部ポート（ルーターでこのパソコンへ転送する番号）' }), f.extPort, h('label', { text: 'パスワード（外出先からは必須。ハッシュで保存します）' }), f.pw,
      h('label', { text: 'グローバル IP の確認先（任意）' }), f.ipurl, cert,
      h('h3', { text: '録画のパソコンへの保存（アーカイブ）' }), arOnL, h('label', { text: '保存先フォルダ' }), f.arDir,
      h('div', { class: 'row' }, '保存期間(日)', f.arDays, '／ 容量の上限(GB)', f.arGB), h('p', { class: 'note', text: '上限を超えると古いものから削除します。カメラ側で消えた録画も、保存済みならタイムラインに残り再生できます。' }),
      h('h3', { text: '先読みキャッシュ' }), h('div', { class: 'row' }, '上限(MB)', f.cache),
      err, h('div', { class: 'actions' }, h('button', { class: 'btn', type: 'button', text: 'キャンセル', onclick: () => d.close() }),
        h('button', { class: 'btn primary', type: 'button', text: '保存', onclick: async () => {
          err.textContent = '';
          const body = { port: +f.port.value, pollSeconds: +f.poll.value, cameraUtcOffsetMinutes: +f.off.value, lanPassword: lanPw.checked,
            cameras: [...camRows.children].map((r) => r._get && r._get()).filter((c) => c && (c.name.trim() || c.host.trim())),
            external: { enabled: extOn.checked, domain: f.domain.value, token: f.token.value, port: +f.extPort.value, newPassword: f.pw.value, ipCheckUrl: f.ipurl.value },
            archive: { enabled: arOn.checked, dir: f.arDir.value, keepDays: +f.arDays.value, maxGB: +f.arGB.value }, cache: { maxMB: +f.cache.value } };
          try { const r = await api('/api/settings', body); d.close(); toast(r.restartNeeded ? '保存しました。ポートや外部公開の変更は、ビューアの再起動後に反映されます。' : '保存しました'); S.sig = null; pollState(); }
          catch (e) { err.textContent = e.message; }
        } }))]);
    d.showModal();
  }
  $('btnSettings').onclick = () => openSettings(false);

  // ---------- bulk delete ----------
  function openBulk() {
    const d = $('dlgBulk'); d.textContent = '';
    const a = S.sel ? S.sel.a : now() - 24 * 3600000, b = S.sel ? S.sel.b : now();
    const from = h('input', { type: 'datetime-local', step: 1, value: T.toInput(a) }), to = h('input', { type: 'datetime-local', step: 1, value: T.toInput(b) });
    const camBoxes = S.cams.map((c) => { const i = h('input', { type: 'checkbox', value: c.id }); i.checked = true; return [i, h('label', { class: 'check' }, i, c.name)]; });
    const noPc = S.info && S.info.archive && S.info.archive.supported === false;
    const scopeOpts = noPc ? [['camera', 'カメラ上の録画']] : [['camera', 'カメラ上の録画'], ['pc', 'パソコンに保存した録画'], ['both', '両方']];
    const radios = scopeOpts.map(([v, l], k) => { const r = h('input', { type: 'radio', name: 'scope', value: v }); r.checked = k === 0; return [r, h('label', { class: 'check' }, r, l)]; });
    const out = h('div'), err = h('p', { class: 'err' }), ok = h('input', { type: 'checkbox' });
    const btnDel = h('button', { class: 'btn danger', type: 'button', text: '削除する', disabled: true });
    const btnPrev = h('button', { class: 'btn primary', type: 'button', text: '対象を確認' });
    let token = null, req = null;
    const reset = () => { token = null; out.textContent = ''; ok.checked = false; btnDel.disabled = true; err.textContent = ''; };
    const getReq = () => ({ from: T.fromInput(from.value), to: T.fromInput(to.value), cams: camBoxes.filter(([i]) => i.checked).map(([i]) => i.value), scope: radios.find(([r]) => r.checked)[0].value });
    [from, to, ...camBoxes.map((x) => x[0]), ...radios.map((x) => x[0])].forEach((el) => el.addEventListener('change', reset));
    ok.addEventListener('change', () => { btnDel.disabled = !(ok.checked && token); });
    btnPrev.onclick = async () => {
      reset(); req = getReq();
      if (isNaN(req.from) || isNaN(req.to) || req.to <= req.from) { err.textContent = '期間を正しく入力してください'; return; }
      try {
        const r = await api('/api/bulk/preview', req); token = r.token;
        out.append(h('div', { class: 'sum' }, h('div', {}, '期間 ' + T.fmtFull(req.from) + ' ～ ' + T.fmtFull(req.to) + '（この期間に始まった録画が対象）'),
          h('div', {}, '対象 ', h('b', { text: r.count + ' 件' })),
          req.scope !== 'pc' ? h('div', { text: 'カメラ上: ' + r.camCount + ' 件 / ' + T.fmtBytes(r.camBytes) }) : null,
          req.scope !== 'camera' ? h('div', { text: 'パソコンに保存した分: ' + r.pcCount + ' 件 / ' + T.fmtBytes(r.pcBytes) }) : null,
          r.protected ? h('div', { class: 'dim', text: '録画中の最新の 1 件は、削除の対象から外しています。' }) : null,
          h('div', { class: 'dim', text: '削除した録画は元に戻せません。' })),
          r.count ? h('label', { class: 'check' }, ok, '上の内容で削除してよいことを確認しました') : h('p', { class: 'note', text: '該当する録画はありません。' }));
      } catch (e) { err.textContent = e.message; }
    };
    btnDel.onclick = async () => {
      btnDel.disabled = true; S.paused = true; S.players.forEach(releasePlayer); S.players.forEach((p) => { p.loaded = [null, null]; p.liveOn = false; p.mode = ''; });
      try {
        const r = await api('/api/bulk/delete', Object.assign({ token }, req));
        d.close(); toast('削除しました（カメラ上 ' + r.deletedCamera + ' 件 / パソコン上 ' + r.deletedPc + ' 件' + ((r.failedCamera || r.failedPc) ? '。失敗 ' + (r.failedCamera + r.failedPc) + ' 件' : '') + '）', !!(r.failedCamera || r.failedPc));
        S.sel = null; S.loadedRange = null; await loadTimeline(true); pollState();
      } catch (e) { err.textContent = e.message; }
      S.paused = false;
    };
    d.append(h('h2', { text: '録画の一括削除' }), h('p', { class: 'note', text: '一覧の画面はありません。期間とカメラを選んで、対象を確認してから削除します。タイムラインの「範囲を選ぶ」で選んだ範囲が、ここに入ります。' }),
      h('label', { text: '期間（日本時間）' }), h('div', { class: 'row' }, from, '～', to), h('label', { text: 'カメラ' }), h('div', {}, ...camBoxes.map((x) => x[1])),
      h('label', { text: '削除する場所' }), h('div', {}, ...radios.map((x) => x[1])), out, err,
      h('div', { class: 'actions' }, h('button', { class: 'btn', type: 'button', text: '閉じる', onclick: () => d.close() }), btnPrev, btnDel));
    d.showModal();
  }
  $('btnBulk').onclick = openBulk;

  // ---------- start ----------
  let started = false;
  async function start() {
    await pollState();
    if (started) return; started = true;
    loadTimeline(true); updateButtons();
    setInterval(() => { if (!S.hidden) pollState(); }, 3000); // a hidden tab asks for nothing (the app's cameras rest) setInterval(prefetchTick, 2500);
    requestAnimationFrame(frame);
  }
  start();
})();
