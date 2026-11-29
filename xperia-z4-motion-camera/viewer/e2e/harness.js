// Starts mock cameras and the viewer for the browser checks.
const { spawn, execFileSync } = require('child_process');
const fs = require('fs');
const os = require('os');
const path = require('path');
const http = require('http');

const ROOT = path.resolve(__dirname, '..');
const OUT = process.env.Z4_OUT || path.join(os.tmpdir(), 'z4viewer-e2e');
const GO = process.env.GO || '/usr/local/go/bin/go';

function sleep(ms) { return new Promise((r) => setTimeout(r, ms)); }
function get(url) {
  return new Promise((res, rej) => http.get(url, (r) => { let b = ''; r.on('data', (d) => (b += d)); r.on('end', () => res(b.trim())); }).on('error', rej));
}
async function waitHttp(url, tries = 100) {
  for (let i = 0; i < tries; i++) { try { await get(url); return; } catch (e) { await sleep(100); } }
  throw new Error('起動しません: ' + url);
}

function build() {
  fs.mkdirSync(OUT, { recursive: true });
  const env = { ...process.env, GOTOOLCHAIN: 'local', PATH: process.env.PATH + ':/usr/local/go/bin' };
  execFileSync(GO, ['build', '-o', path.join(OUT, 'z4viewer'), '.'], { cwd: ROOT, env });
  execFileSync(GO, ['build', '-o', path.join(OUT, 'mockcam'), './tools/mockcam'], { cwd: ROOT, env });
}

// opts: { cameras: 3, many: 0, config: {...overrides}, empty: false }
async function start(opts = {}) {
  const media = process.env.Z4_MEDIA;
  if (!media) throw new Error('Z4_MEDIA (clip1.webm..clip3.webm のフォルダ) を指定してください');
  const dir = fs.mkdtempSync(path.join(OUT, 'run-'));
  const n = opts.cameras ?? 3;
  const mock = spawn(path.join(OUT, 'mockcam'), ['-media', media, '-base', '18081', '-n', String(n || 3), '-ctl', '18099', '-many', String(opts.many || 0)], { stdio: 'inherit' });
  await waitHttp('http://127.0.0.1:18099/names/1');
  const cfg = {
    port: 18090, pollSeconds: 2, cameraUtcOffsetMinutes: 540, sessionSecret: 'e2e-secret',
    cameras: opts.empty ? [] : [1, 2, 3].slice(0, n).map((i) => ({ id: 'cam' + i, name: ['玄関', 'リビング', '庭'][i - 1], host: '127.0.0.1:' + (18080 + i) })),
    external: { enabled: false, port: 18443 },
    archive: { enabled: false, dir: path.join(dir, 'archive'), keepDays: 30, maxGB: 5 },
    cache: { dir: path.join(dir, 'cache'), maxMB: 256 },
    ...(opts.config || {}),
  };
  if (opts.empty) { delete cfg.pollSeconds; }
  fs.writeFileSync(path.join(dir, 'config.json'), JSON.stringify(cfg));
  const viewer = spawn(path.join(OUT, 'z4viewer'), ['-data', dir, '-no-browser'], { stdio: 'inherit' });
  await waitHttp('http://127.0.0.1:18090/api/state');
  return {
    dir, url: 'http://127.0.0.1:18090/',
    ctl: (p) => get('http://127.0.0.1:18099/' + p),
    stop() { viewer.kill(); mock.kill(); },
  };
}

module.exports = { build, start, sleep, get, OUT };
