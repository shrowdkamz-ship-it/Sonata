// Sonata for PC: the window, the app files, and a few things the page can't do by itself.
const { app, BrowserWindow, protocol, net, session, shell, ipcMain, dialog, Notification, screen, powerMonitor, powerSaveBlocker } = require('electron');
const path = require('path');
const fs = require('fs');
const { pathToFileURL } = require('url');
const { Net, onLan } = require('./net');
const { Cast } = require('./cast');
const id3 = require('./id3');

// The app's own pages are served from app://sonata/, which behaves like a normal secure website
// (saved data, folder access and online lyrics all work), but everything comes from inside the app.
protocol.registerSchemesAsPrivileged([
  { scheme: 'app', privileges: { standard: true, secure: true, supportFetchAPI: true, stream: true, corsEnabled: true } },
  // media://local/<path> gives the page the songs inside the music folders you chose, and nothing else
  { scheme: 'media', privileges: { standard: true, secure: true, supportFetchAPI: true, stream: true, corsEnabled: true } },
]);

/* ---------- music folders ---------- */
const SONG = /\.(mp3|m4a|aac|wav|flac|ogg|opus)$/i;
const TYPES = { mp3: 'audio/mpeg', m4a: 'audio/mp4', aac: 'audio/aac', wav: 'audio/wav', flac: 'audio/flac', ogg: 'audio/ogg', opus: 'audio/ogg' };
const ROOTS_FILE = () => path.join(app.getPath('userData'), 'folders.json');
let roots = [];
function loadRoots() {
  try {
    roots = JSON.parse(fs.readFileSync(ROOTS_FILE(), 'utf8')).filter((r) => typeof r === 'string');
  } catch {
    roots = [];
  }
}
function saveRoots() {
  try {
    fs.writeFileSync(ROOTS_FILE(), JSON.stringify(roots));
  } catch {}
}
const norm = (p) => path.resolve(p).toLowerCase();
const allowed = (p) => roots.some((r) => {
  const a = norm(r), b = norm(p);
  return b === a || b.startsWith(a.endsWith(path.sep) ? a : a + path.sep);
});

// Every song inside a folder (and its sub-folders), skipping hidden and system folders.
async function walk(dir, out, root, depth = 0, prefix = '') {
  if (depth > 12 || out.length > 50000) return;
  let ents;
  try {
    ents = await fs.promises.readdir(dir, { withFileTypes: true });
  } catch {
    return;
  }
  for (const e of ents) {
    if (e.name.startsWith('.') || e.name.startsWith('$')) continue;
    const p = path.join(dir, e.name);
    if (e.isDirectory()) await walk(p, out, root, depth + 1, prefix);
    else if (e.isFile() && SONG.test(e.name)) {
      try {
        const st = await fs.promises.stat(p);
        out.push({ fp: p, name: e.name, rel: prefix + path.relative(root, p).split(path.sep).join('/'), size: st.size, mtime: Math.round(st.mtimeMs) });
      } catch {}
    }
  }
}

// Serves a song file, including just a part of it (so tags and covers can be read without loading the whole file).
// media://jam/<address>: a song or cover from a phone in the Jam (only /jam/file and /jam/art on the local network)
function serveJam(req) {
  const u = new URL(req.url);
  const target = decodeURIComponent(u.pathname.replace(/^\//, ''));
  const cors = { 'access-control-allow-origin': '*', 'access-control-expose-headers': 'content-length,content-range,accept-ranges' };
  let t;
  try {
    t = new URL(target);
  } catch {
    return new Response('Not found', { status: 404, headers: cors });
  }
  if (t.protocol !== 'http:' || !/^\/jam\/(file|art)\/[0-9a-f]{8,40}\/\d+$/.test(t.pathname) || !onLan(t.hostname))
    return new Response('Not found', { status: 404, headers: cors });
  return new Promise((ok) => {
    const h = {};
    const range = req.headers.get('range');
    if (range) h.Range = range;
    const r = require('http').get(t, { headers: h, timeout: 8000 }, (res) => {
      const out = { ...cors };
      for (const k of ['content-type', 'content-length', 'content-range', 'accept-ranges']) if (res.headers[k]) out[k] = res.headers[k];
      ok(new Response(require('stream').Readable.toWeb(res), { status: res.statusCode || 502, headers: out }));
    });
    r.on('timeout', () => r.destroy());
    r.on('error', () => ok(new Response('Not reachable', { status: 502, headers: cors })));
  });
}

async function serveSong(req) {
  const u = new URL(req.url);
  if (u.host === 'jam') return serveJam(req);
  const fp = decodeURIComponent(u.pathname.replace(/^\//, ''));
  const cors = { 'access-control-allow-origin': '*', 'access-control-expose-headers': 'content-length,content-range,accept-ranges' };
  if (!fp || !allowed(fp) || !SONG.test(fp)) return new Response('Not found', { status: 404, headers: cors });
  let st;
  try {
    st = await fs.promises.stat(fp);
  } catch {
    return new Response('Not found', { status: 404, headers: cors });
  }
  const type = TYPES[path.extname(fp).slice(1).toLowerCase()] || 'application/octet-stream';
  const base = { ...cors, 'content-type': type, 'accept-ranges': 'bytes' };
  if (req.method === 'HEAD') return new Response(null, { status: 200, headers: { ...base, 'content-length': String(st.size) } });
  const m = /bytes=(\d*)-(\d*)/.exec(req.headers.get('range') || '');
  if (m && st.size > 0) {
    let start = m[1] === '' ? Math.max(0, st.size - Number(m[2])) : Number(m[1]);
    let end = m[1] !== '' && m[2] !== '' ? Math.min(Number(m[2]), st.size - 1) : st.size - 1;
    if (start > end || start >= st.size) return new Response(null, { status: 416, headers: { ...base, 'content-range': `bytes */${st.size}` } });
    const stream = fs.createReadStream(fp, { start, end });
    return new Response(require('stream').Readable.toWeb(stream), { status: 206, headers: { ...base, 'content-length': String(end - start + 1), 'content-range': `bytes ${start}-${end}/${st.size}` } });
  }
  return new Response(require('stream').Readable.toWeb(fs.createReadStream(fp)), { status: 200, headers: { ...base, 'content-length': String(st.size) } });
}

const APP_DIR = path.join(__dirname, 'app');
const STATE = () => path.join(app.getPath('userData'), 'window.json');
let win = null;

// Only one Sonata window: opening it again brings the first one forward.
if (!app.requestSingleInstanceLock()) app.quit();
app.on('second-instance', () => {
  if (!win) return;
  if (win.isMinimized()) win.restore();
  win.focus();
});

function readState() {
  try {
    return JSON.parse(fs.readFileSync(STATE(), 'utf8'));
  } catch {
    return {};
  }
}

function saveState() {
  if (!win || win.isDestroyed()) return;
  try {
    const b = win.getNormalBounds();
    fs.writeFileSync(STATE(), JSON.stringify({ ...b, max: win.isMaximized() || win.isFullScreen() }));
  } catch {}
}

// full screen, kept track of so Sonata comes back from the taskbar or the bubble the way it was
let fullOn = false, fullLeftAt = 0, fullAtMin = false;
function fsTell() {
  if (win && !win.isDestroyed()) win.webContents.send('sonata:win', { full: win.isFullScreen() });
}

function createWindow() {
  const s = readState();
  win = new BrowserWindow({
    width: s.width || 1280,
    height: s.height || 820,
    x: s.x,
    y: s.y,
    minWidth: 1000,
    minHeight: 640,
    title: 'Sonata',
    backgroundColor: '#0e0e13',
    icon: path.join(__dirname, 'build', 'icon.png'),
    autoHideMenuBar: true,
    show: false,
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true,
      sandbox: true,
      spellcheck: false,
      // a music player keeps working while minimised: without this, Windows slows its timers to once a minute,
      // so Next / Previous from the bubble seemed frozen until Sonata was opened again
      backgroundThrottling: false,
    },
  });
  win.removeMenu();
  if (s.max) win.setFullScreen(true);
  win.once('ready-to-show', () => win.show());
  win.on('close', saveState);
  win.on('focus', () => win.flashFrame(false));
  // the floating bubble: shown while Sonata is minimised and music plays, gone when Sonata is back
  win.on('minimize', () => {
    // remember full screen: Windows can drop it while minimised, and Sonata should come back the way it was
    fullAtMin = fullOn || win.isFullScreen() || Date.now() - fullLeftAt < 600;
    bubbleMaybe(true);
    setTimeout(() => bubbleMaybe(), 400);
  });
  win.on('hide', () => bubbleMaybe(true));
  // Alt+Tab (or clicking another window): Sonata stays open behind, and the bubble shows while you're elsewhere
  win.on('blur', () =>
    setTimeout(() => {
      if (!win || win.isDestroyed() || win.isFocused() || win.isMinimized() || dlgOpen || shrBusy) return;
      bubbleMaybe(true);
    }, 250)
  );
  const back = () => {
    bubbleHide();
    bubGone = false; // the next time Sonata is minimised, the bubble is back
    if (win.isDestroyed() || win.isMinimized()) return;
    win.setOpacity(1);
    if (fullAtMin && !win.isFullScreen()) win.setFullScreen(true);
    fullAtMin = false;
    fsTell();
    setTimeout(fsTell, 300);
  };
  win.on('restore', back);
  win.on('show', back);
  win.on('focus', back);
  // closing Sonata closes its small windows too (the bubble, the floating mini player)
  win.on('closed', () => BrowserWindow.getAllWindows().forEach((w) => w.destroy()));

  // The window's expand (maximize) button fills the whole screen, over the taskbar too.
  // Moving the mouse to the top edge shows Sonata's own minimize / expand / close buttons (pc/app/index.html, #wbar).
  win.on('maximize', () => {
    // On some laptops Windows puts the window back to "maximized" right after it leaves full screen; that used to
    // count as pressing expand again and threw Sonata straight back into full screen, so it could never be left.
    if (Date.now() - fullLeftAt < 1500) {
      win.unmaximize();
      return;
    }
    win.setFullScreen(true);
  });
  win.on('enter-full-screen', () => {
    fullOn = true;
    fsTell();
  });
  win.on('leave-full-screen', () => {
    // (Windows may leave full screen on its own while minimising: that doesn't count)
    if (win.isMinimized()) return;
    fullOn = false;
    fullLeftAt = Date.now();
    // coming back from full screen lands on a normal window, not a maximized one (that would go full screen again)
    if (win.isMaximized()) win.unmaximize();
    // (and once more a moment later, for the laptops where Windows maximizes it after this)
    setTimeout(() => {
      if (win && !win.isDestroyed() && !win.isFullScreen() && win.isMaximized()) win.unmaximize();
    }, 250);
    fsTell();
  });
  win.webContents.on('did-finish-load', fsTell);
  win.webContents.on('before-input-event', (e, i) => {
    if (i.type === 'keyDown' && i.key === 'F11') {
      e.preventDefault();
      win.setFullScreen(!win.isFullScreen());
    }
  });
  win.webContents.on('did-start-loading', () => {
    pageReady = false;
  });

  // Links to websites open in the normal browser, never inside Sonata.
  win.webContents.setWindowOpenHandler(({ url, frameName }) => {
    // the floating mini player: a small window that stays on top of other windows
    if (url === 'about:blank' && frameName === 'sonatamini')
      return {
        action: 'allow',
        overrideBrowserWindowOptions: { width: 440, height: 230, minWidth: 320, minHeight: 170, title: 'Sonata', alwaysOnTop: true, maximizable: false, fullscreenable: false, autoHideMenuBar: true, backgroundColor: '#15121f', icon: path.join(__dirname, 'build', 'icon.png') },
      };
    if (/^https:\/\//.test(url)) shell.openExternal(url);
    return { action: 'deny' };
  });
  win.webContents.on('did-create-window', (cw) => {
    cw.removeMenu();
    cw.setAlwaysOnTop(true, 'floating');
    cw.webContents.setWindowOpenHandler(() => ({ action: 'deny' }));
  });
  win.webContents.on('will-navigate', (e, url) => {
    if (!url.startsWith('app://sonata/')) {
      e.preventDefault();
      if (/^https:\/\//.test(url)) shell.openExternal(url);
    }
  });

  win.loadURL('app://sonata/index.html');
}

app.whenReady().then(() => {
  protocol.handle('app', (req) => {
    const u = new URL(req.url);
    let p = decodeURIComponent(u.pathname);
    if (p === '/' || p === '') p = '/index.html';
    const f = path.normalize(path.join(APP_DIR, p));
    if (!f.startsWith(APP_DIR + path.sep)) return new Response('Not found', { status: 404 });
    return net.fetch(pathToFileURL(f).toString());
  });

  // Let the app read the music folder you pick, and play sound, without extra pop-ups.
  const OK = new Set(['fileSystem', 'media', 'clipboard-sanitized-write', 'fullscreen', 'notifications']);
  const fromApp = (wc) => !!wc && wc.getURL().startsWith('app://sonata/');
  session.defaultSession.setPermissionRequestHandler((wc, perm, cb) => cb(fromApp(wc) && OK.has(perm)));
  session.defaultSession.setPermissionCheckHandler((wc, perm) => fromApp(wc) && OK.has(perm));

  loadRoots();
  protocol.handle('media', serveSong);

  // The normal Windows "choose a folder" window
  ipcMain.handle('sonata:pickFolder', async () => {
    const r = await dlg(win, { title: 'Choose your music folder', buttonLabel: 'Use this folder', properties: ['openDirectory'] });
    if (r.canceled || !r.filePaths[0]) return null;
    roots = [r.filePaths[0]];
    saveRoots();
    return r.filePaths[0];
  });
  ipcMain.handle('sonata:folders', () => roots.slice());
  // several music folders: the first one's songs keep their names; songs from the others start with the folder's name
  ipcMain.handle('sonata:foldersInfo', () => roots.map((r) => ({ path: r, ok: fs.existsSync(r) })));
  ipcMain.handle('sonata:addFolder', async () => {
    const r = await dlg(win, { title: 'Add a music folder', buttonLabel: 'Add this folder', properties: ['openDirectory'] });
    if (r.canceled || !r.filePaths[0]) return null;
    const f = r.filePaths[0];
    if (allowed(f)) return { roots: roots.slice(), already: true };
    const inside = (a, b) => norm(a).startsWith(norm(b).endsWith(path.sep) ? norm(b) : norm(b) + path.sep);
    roots = roots.filter((x) => !inside(x, f)).concat(f);
    saveRoots();
    return { roots: roots.slice(), added: f };
  });
  ipcMain.handle('sonata:removeFolder', (_e, f) => {
    roots = roots.filter((x) => x !== f);
    saveRoots();
    return roots.slice();
  });
  ipcMain.handle('sonata:scan', async () => {
    const out = [];
    for (let i = 0; i < roots.length; i++) await walk(roots[i], out, roots[i], 0, i ? path.basename(roots[i]) + '/' : '');
    return out;
  });

  // the bubble and the window buttons first, so a Wi-Fi problem can never take them down
  bubbleWire();
  setTimeout(() => {
    try {
      shrPrepare();
    } catch (e) {
      console.error('shrink window', e);
    }
  }, 2500);
  ipcMain.on('sonata:winMin', () => minToBubble());
  ipcMain.on('sonata:winFull', (_e, on) => win && win.setFullScreen(!!on));
  ipcMain.on('sonata:winClose', () => win && win.close());
  try {
    wifi();
  } catch (e) {
    console.error('Wi-Fi features could not start', e);
  }

  // Deleting a song moves it to the Recycle Bin (only songs inside your music folder)
  ipcMain.handle('sonata:trash', async (_e, fp) => {
    if (typeof fp !== 'string' || !SONG.test(fp) || !allowed(fp)) return false;
    try {
      await shell.trashItem(path.resolve(fp));
      return true;
    } catch {
      return false;
    }
  });

  // Renaming a song also writes the new title into the file (MP3 only)
  ipcMain.handle('sonata:tagTitle', async (_e, fp, t) => {
    if (typeof fp !== 'string' || typeof t !== 'string' || !SONG.test(fp) || !allowed(fp)) return 'err';
    t = t.trim().slice(0, 200);
    if (!t) return 'err';
    if (!/\.mp3$/i.test(fp)) return 'type';
    try {
      return id3.setTitle(path.resolve(fp), t) === 'ok' ? 'ok' : 'type';
    } catch {
      return 'err';
    }
  });

  ipcMain.on('sonata:version', (e) => {
    e.returnValue = app.getVersion();
  });
  ipcMain.on('sonata:open', (_e, url) => {
    if (typeof url === 'string' && /^https:\/\//.test(url)) shell.openExternal(url);
  });

  createWindow();
});

/* ---------- the floating bubble and its mini bar (app/bubble.html) ----------
   While Sonata is minimised and music plays, a small round Sonata bubble floats on top of other windows.
   Drag it anywhere (it snaps to the nearest side and remembers where it was); click it for the mini bar. */
let bub = null, bubSt = { has: false }, bubMode = 'bubble', bubDrag = null, bubAt = null, bubGone = false; // bubGone: its x was clicked
const BUBF = () => path.join(app.getPath('userData'), 'bubble.json');
const BUB = { w: 84, h: 84 }, BAR = { w: 600, h: 122 };
function bubArea(x, y) {
  return screen.getDisplayNearestPoint({ x: Math.round(x), y: Math.round(y) }).workArea;
}
function bubHome() {
  if (bubAt) return bubAt;
  try {
    const p = JSON.parse(fs.readFileSync(BUBF(), 'utf8'));
    const a = bubArea(p.x, p.y);
    if (p.x >= a.x - 20 && p.x <= a.x + a.width && p.y >= a.y - 20 && p.y <= a.y + a.height) return (bubAt = p);
  } catch {}
  const a = screen.getPrimaryDisplay().workArea;
  return (bubAt = { x: a.x + a.width - BUB.w - 12, y: a.y + Math.round(a.height * 0.4) });
}
function bubSide() {
  const p = bubHome(), a = bubArea(p.x, p.y);
  return p.x + BUB.w / 2 < a.x + a.width / 2 ? 'left' : 'right';
}
let bubPosAt = 0;
function bubSend(extra) {
  // the position is brought up to date for the time that passed since Sonata last sent it (e.g. while the bubble was hidden)
  const pos = bubSt.playing && bubPosAt ? (bubSt.pos || 0) + (Date.now() - bubPosAt) / 1000 * (bubSt.rate || 1) : bubSt.pos;
  if (bub && !bub.isDestroyed()) bub.webContents.send('bub:state', { ...bubSt, pos, mode: bubMode, side: bubSide(), ...(extra || {}) });
}
// Windows can refuse to make a non-resizable window smaller (bar back to bubble): allow it for a moment.
// The shape keeps clicks only on what you can see, so a too-wide window never blocks what's behind it.
function bubFit(b) {
  bub.setResizable(true);
  bub.setBounds(b);
  bub.setResizable(false);
  try {
    if (process.platform !== 'darwin') bub.setShape(bubMode === 'bubble' ? [{ x: 0, y: 0, width: BUB.w, height: BUB.h }] : [{ x: 0, y: 0, width: BAR.w, height: BAR.h }]);
  } catch {}
}
function bubPlace() {
  if (!bub || bub.isDestroyed()) return;
  const p = bubHome();
  if (bubMode === 'bubble') bubFit({ x: p.x, y: p.y, width: BUB.w, height: BUB.h });
  else {
    const a = bubArea(p.x, p.y);
    // the bar opens from the bubble towards the middle of the screen
    let x = bubSide() === 'left' ? p.x : p.x + BUB.w - BAR.w;
    x = Math.max(a.x + 4, Math.min(x, a.x + a.width - BAR.w - 4));
    const y = Math.max(a.y + 4, Math.min(p.y - (BAR.h - BUB.h) / 2, a.y + a.height - BAR.h - 4));
    bubFit({ x: Math.round(x), y: Math.round(y), width: BAR.w, height: BAR.h });
  }
}
// force: Sonata was just minimised (Windows doesn't always say "minimised" yet at that moment)
// pop: 'pop' bounces the bubble in, 'land' is the softer landing after Sonata shrank into it
/* How long the bubble stays when nothing is happening: while music plays it never goes away by itself (only its x,
   or opening Sonata, removes it). Once the music has been paused for 15 minutes, it goes; pressing play (media keys)
   brings it back. */
const BUB_IDLE = 15 * 60 * 1000;
let bubQuietSince = 0; // when the music last stopped playing (0 while it plays)
const bubIdle = () => !bubSt.playing && bubQuietSince && Date.now() - bubQuietSince >= BUB_IDLE;
function bubbleMaybe(force, pop = 'pop') {
  if (!bubSt.has || bubSt.off || bubGone) return;
  if (!bubSt.playing && !(bub && !bub.isDestroyed() && bub.isVisible())) return; // only appears for music that plays
  if (!win || win.isDestroyed() || shrBusy) return;
  if (!force && !(win.isMinimized() || !win.isVisible() || !win.isFocused())) return;
  if (win.isFocused()) return;
  const was = !!(bub && !bub.isDestroyed() && bub.isVisible());
  if (!bub || bub.isDestroyed()) {
    bub = new BrowserWindow({
      width: BUB.w, height: BUB.h, frame: false, transparent: true, resizable: false, movable: true, minimizable: false, maximizable: false, fullscreenable: false,
      skipTaskbar: true, alwaysOnTop: true, focusable: false, hasShadow: false, show: false, title: 'Sonata',
      webPreferences: { preload: path.join(__dirname, 'bubble-preload.js'), contextIsolation: true, sandbox: true, spellcheck: false },
    });
    bub.setAlwaysOnTop(true, 'floating');
    bub.setVisibleOnAllWorkspaces(true);
    bub.loadURL('app://sonata/bubble.html');
    bub.webContents.on('did-finish-load', bubSend);
    bub.webContents.setWindowOpenHandler(() => ({ action: 'deny' }));
    bub.webContents.on('will-navigate', (e) => e.preventDefault());
    bub.on('closed', () => (bub = null));
    // if Windows ever stops or loses the bubble's page, make a fresh bubble instead of leaving it gone
    bub.webContents.on('render-process-gone', () => {
      const b = bub;
      bub = null;
      try { if (b && !b.isDestroyed()) b.destroy(); } catch {}
      setTimeout(() => bubbleMaybe(true), 500);
    });
  }
  bubMode = 'bubble';
  bubPlace();
  const popNow = was ? null : { pop };
  if (bub.webContents.isLoading()) bub.webContents.once('did-finish-load', () => bubSend(popNow));
  else bubSend(popNow);
  bub.showInactive();
}

/* The – button: Sonata minimises straight away and (when the bubble is going to show) the song's cover
   shrinks into the spot where the bubble sits. The see-through window that plays this is made once, ahead of time,
   so a click never waits for anything. If it isn't ready, Sonata simply minimises and the bubble bounces in. */
let shr = null, shrReady = false, shrBusy = false;
function shrPrepare() {
  if (shr && !shr.isDestroyed()) return;
  shrReady = false;
  const o = new BrowserWindow({
    width: 400, height: 300, frame: false, transparent: true, resizable: false, movable: false, focusable: false,
    skipTaskbar: true, alwaysOnTop: true, hasShadow: false, show: false, enableLargerThanScreen: true, title: 'Sonata',
    webPreferences: { preload: path.join(__dirname, 'bubble-preload.js'), contextIsolation: true, sandbox: true, spellcheck: false, backgroundThrottling: false },
  });
  shr = o;
  o.setAlwaysOnTop(true, 'screen-saver');
  o.setIgnoreMouseEvents(true);
  o.webContents.setWindowOpenHandler(() => ({ action: 'deny' }));
  o.webContents.on('will-navigate', (e) => e.preventDefault());
  o.webContents.once('did-finish-load', () => {
    shrReady = true;
  });
  o.webContents.ipc.on('shr:done', () => shrEnd());
  o.on('closed', () => {
    if (shr === o) {
      shr = null;
      shrReady = shrBusy = false;
    }
  });
  o.loadURL('app://sonata/shrink.html');
}
let shrGuard = 0;
function shrEnd() {
  clearTimeout(shrGuard);
  if (!shrBusy) return;
  shrBusy = false;
  if (shr && !shr.isDestroyed()) shr.hide();
  if (win && !win.isDestroyed()) win.setOpacity(1); // (minimised by now, so this can't be seen)
  bubbleMaybe(true, 'land');
}
function minToBubble() {
  if (!win || win.isDestroyed()) return;
  const will = bubSt.has && bubSt.playing && !bubSt.off;
  if (!will || !shrReady || shrBusy || !shr || shr.isDestroyed()) {
    win.minimize();
    if (!shr || shr.isDestroyed()) shrPrepare();
    return;
  }
  const from = win.getContentBounds(), d = screen.getDisplayMatching(from).bounds, to = bubHome();
  shrBusy = true;
  // the window goes at once; the cover carries on into the bubble
  win.setOpacity(0);
  win.minimize();
  shr.setBounds({ x: d.x, y: d.y, width: d.width, height: d.height });
  shr.webContents.send('shr:go', {
    cover: bubSt.cover || '',
    from: { x: from.x - d.x, y: from.y - d.y, w: from.width, h: from.height },
    to: { x: to.x - d.x + 8, y: to.y - d.y + 8, w: 68, h: 68 },
    ac: bubSt.ac || '',
  });
  setTimeout(() => {
    if (shrBusy && shr && !shr.isDestroyed()) shr.showInactive();
  }, 16);
  shrGuard = setTimeout(shrEnd, 1200); // if the animation never reports back, show the bubble anyway
}
function bubbleHide() {
  if (bub && !bub.isDestroyed()) bub.hide();
  bubMode = 'bubble';
}
/* Keeps the PC from putting Sonata to sleep while music plays, and keeps the bubble where it should be:
   every few seconds it checks the bubble is still showing and still on top (Windows can quietly drop "always on top"
   after a while), puts it back if not, and takes it away once the music has been paused for 15 minutes. */
let bubAwakeId = -1;
// Sonata's own folder pickers take the focus too; the bubble shouldn't pop up for those
let dlgOpen = false;
async function dlg(w, o) {
  dlgOpen = true;
  try {
    return await dialog.showOpenDialog(w, o);
  } finally {
    dlgOpen = false;
  }
}
function bubAwake() {
  const want = !!bubSt.playing;
  try {
    if (want && bubAwakeId < 0) bubAwakeId = powerSaveBlocker.start('prevent-app-suspension');
    else if (!want && bubAwakeId >= 0) {
      powerSaveBlocker.stop(bubAwakeId);
      bubAwakeId = -1;
    }
  } catch {}
}
function bubWatch() {
  if (!win || win.isDestroyed() || shrBusy) return;
  const away = win.isMinimized() || !win.isVisible() || (!win.isFocused() && !dlgOpen);
  const shown = !!(bub && !bub.isDestroyed() && bub.isVisible());
  if (shown && (bubIdle() || !bubSt.has || bubSt.off || !away)) {
    if (!away) return; // Sonata is open: the window's own events look after the bubble
    bubbleHide();
    return;
  }
  if (!away || !bubSt.has || bubSt.off || bubGone || bubIdle()) return;
  if (!shown) {
    if (bubSt.playing) bubbleMaybe(true);
    return;
  }
  try {
    bub.setAlwaysOnTop(true, 'floating');
    bub.moveTop();
  } catch {}
}
function bubbleWire() {
  setInterval(bubWatch, 5000);
  for (const ev of ['resume', 'unlock-screen']) powerMonitor.on(ev, () => setTimeout(bubWatch, 1500));
  // what's playing, from the page (only sent while it changes)
  ipcMain.on('sonata:bubState', (_e, st) => {
    if (!st || typeof st !== 'object') return;
    const clean = {};
    for (const k of ['title', 'artist', 'line', 'ac']) if (k in st) clean[k] = String(st[k] || '').slice(0, 300);
    if ('cover' in st) clean.cover = typeof st.cover === 'string' && /^data:image\/(jpeg|png);base64,/.test(st.cover) && st.cover.length < 200000 ? st.cover : '';
    for (const k of ['has', 'playing', 'liked', 'off', 'shuf']) if (k in st) clean[k] = !!st[k];
    for (const k of ['pos', 'dur']) if (k in st) clean[k] = Math.max(0, +st[k] || 0);
    if ('pos' in clean) bubPosAt = Date.now();
    if ('rate' in st) clean.rate = Math.min(4, Math.max(0.25, +st.rate || 1));
    if ('lyo' in st) clean.lyo = Math.max(-30, Math.min(30, +st.lyo || 0));
    // the song's timed lyrics (time, line), so the bubble keeps them in step on its own clock
    if ('lys' in st) clean.lys = Array.isArray(st.lys) ? st.lys.slice(0, 2000).map(x => [Math.max(0, +(x && x[0]) || 0), String((x && x[1]) || '').slice(0, 300)]) : null;
    if ('playing' in clean && clean.playing !== bubSt.playing) bubQuietSince = clean.playing ? 0 : Date.now();
    bubSt = { ...bubSt, ...clean };
    bubAwake();
    if (bub && !bub.isDestroyed() && bub.isVisible()) {
      if (!bubSt.has || bubSt.off) bubbleHide();
      else bubSend();
    } else bubbleMaybe();
  });
  ipcMain.on('bub:cmd', (_e, c) => {
    if (c === 'dismiss') {
      bubGone = true;
      bubbleHide();
    } else if (c === 'bar' || c === 'bubble') {
      bubMode = c;
      bubPlace();
      bubSend();
    } else if (c === 'open') {
      bubbleHide();
      if (win && !win.isDestroyed()) {
        win.setOpacity(1);
        if (win.isMinimized()) win.restore();
        win.show();
        win.focus();
      }
    } else if (/^seek:(0|1|0?\.\d{1,6}|1\.0+)$/.test(c) && win && !win.isDestroyed()) win.webContents.send('sonata:bubCmd', c);
    else if (['toggle', 'next', 'prev', 'like', 'shuffle'].includes(c) && win && !win.isDestroyed()) win.webContents.send('sonata:bubCmd', c);
  });
  ipcMain.on('bub:drag', (_e, phase, x, y) => {
    if (!bub || bub.isDestroyed()) return;
    const b = bub.getBounds();
    if (phase === 'start') bubDrag = { dx: x - b.x, dy: y - b.y, w: bubMode === 'bubble' ? BUB.w : BAR.w, h: bubMode === 'bubble' ? BUB.h : BAR.h, moved: false };
    else if (phase === 'move' && bubDrag) {
      bubDrag.moved = true;
      // the size is given again with every move: on Windows with display scaling (125%, 150%) moving a window by
      // position alone makes it grow a little each time, which stretched and cut off the expanded bubble while dragging
      bub.setBounds({ x: Math.round(x - bubDrag.dx), y: Math.round(y - bubDrag.dy), width: bubDrag.w, height: bubDrag.h });
    } else if (phase === 'end' && bubDrag) {
      const moved = bubDrag.moved;
      bubDrag = null;
      if (!moved) return;
      const nb = bub.getBounds(), a = bubArea(nb.x + nb.width / 2, nb.y + nb.height / 2);
      // let go: it snaps to the nearest side of the screen and remembers the spot
      let bx = bubMode === 'bubble' ? nb.x : bubSide() === 'left' ? nb.x : nb.x + nb.width - BUB.w;
      const by = bubMode === 'bubble' ? nb.y : nb.y + (nb.height - BUB.h) / 2;
      bx = bx + BUB.w / 2 < a.x + a.width / 2 ? a.x + 12 : a.x + a.width - BUB.w - 12;
      bubAt = { x: Math.round(bx), y: Math.round(Math.max(a.y + 8, Math.min(by, a.y + a.height - BUB.h - 8))) };
      try {
        fs.writeFileSync(BUBF(), JSON.stringify(bubAt));
      } catch {}
      bubPlace();
      bubSend();
    }
  });
}

/* ---------- Connect: friends and songs over the Wi-Fi (see net.js) ---------- */
let near = null, tv = null, pageReady = false;
function bringForward() {
  if (!win) return;
  if (win.isMinimized()) win.restore();
  win.show();
  win.focus();
}
function wifi() {
  near = new Net({
    emit: (m) => {
      if (!win || win.isDestroyed() || !pageReady) return false;
      win.webContents.send('sonata:net', m);
      return true;
    },
    // a Windows notification when Sonata isn't the window in front
    notify: (m) => {
      if (!win || win.isDestroyed() || win.isFocused() || !Notification.isSupported()) return;
      const p = m.p || {}, who = String(p.n || 'Someone').slice(0, 20);
      let title, body;
      if (m.t === 'offer') {
        const g = p.song || {}, n = Array.isArray(p.songs) ? Math.max(1, p.songs.length) : 1;
        title = n > 1 ? `${who} wants to send you ${n} songs` : `${who} wants to send you a song`;
        body = `\u201c${String(g.t || g.n || 'A song').slice(0, 80)}\u201d${n > 1 ? ` and ${n - 1} more` : ''} \u00b7 Click to open Sonata and accept`;
      } else if (m.t === 'jaminvite') {
        title = `${who} invited you to a Jam`;
        body = 'Click to open Sonata and join';
      } else if (m.t === 'friendreq') {
        title = `${who} wants to add you as a friend`;
        body = 'Click to open Sonata';
      } else return;
      try {
        const n = new Notification({ title, body, icon: path.join(__dirname, 'build', 'icon.png') });
        n.on('click', bringForward);
        n.show();
        win.flashFrame(true);
      } catch {}
    },
    songAllowed: (fp) => typeof fp === 'string' && SONG.test(fp) && allowed(fp),
    // songs friends send go into a "Sonata" folder inside your music folder, so they join your library
    typeOf: (fp) => TYPES[path.extname(fp).slice(1).toLowerCase()] || 'application/octet-stream',
    saveDir: () => (roots[0] ? { dir: path.join(roots[0], 'Sonata'), root: roots[0] } : { dir: path.join(app.getPath('music'), 'Sonata'), root: null }),
  });
  const str = (x, n = 300) => String(x == null ? '' : x).slice(0, n);
  // Play on TV (cast.js)
  tv = new Cast({ net: near, emit: (m) => near.emit(m) });
  ipcMain.on('sonata:castScan', () => tv.scan());
  ipcMain.on('sonata:castSelect', (_e, id, name) => tv.select(str(id, 200), str(name, 60)));
  ipcMain.on('sonata:castStop', () => tv.stop());
  ipcMain.on('sonata:castVolume', (_e, v) => tv.volume(+v));
  ipcMain.on('sonata:castLoad', (_e, o) => {
    if (o && typeof o === 'object') tv.load({ ...o, fp: str(o.fp, 2000), art: o.art instanceof Uint8Array ? Buffer.from(o.art) : null });
  });
  ipcMain.on('sonata:castCmd', (_e, type, pos) => {
    if (['PLAY', 'PAUSE', 'SEEK'].includes(type)) tv.cmd(type, +pos || 0);
  });
  ipcMain.on('sonata:castCustom', (_e, o) => {
    if (o && typeof o === 'object' && JSON.stringify(o).length < 64000) tv.custom(o);
  });
  ipcMain.on('sonata:netReady', () => {
    pageReady = true;
  });
  ipcMain.on('sonata:netStart', () => near.startLooking());
  ipcMain.on('sonata:netStop', () => near.stopLooking());
  ipcMain.on('sonata:netProfile', (_e, p) => {
    if (p && typeof p === 'object') near.setProfile({ i: str(p.i, 16), n: str(p.n, 20), c: str(p.c, 9) });
  });
  ipcMain.on('sonata:netVisible', (_e, on) => near.setVisible(!!on));
  ipcMain.on('sonata:netFriend', (_e, h, port) => near.sendFriend(str(h, 64), +port || 0));
  ipcMain.on('sonata:netSendSong', (_e, fp, h, port, meta) => near.offerSong(str(fp, 2000), meta && typeof meta === 'object' ? meta : {}, str(h, 64), +port || 0));
  ipcMain.on('sonata:netSendSongs', (_e, list, h, port, batch) => near.offerSongs(Array.isArray(list) ? list.slice(0, 200).map((x) => ({ fp: str(x && x.fp, 2000), meta: x && x.meta && typeof x.meta === 'object' ? x.meta : {}, cover: x && typeof x.cover === 'string' && x.cover.length < 3000000 ? x.cover : '' })) : [], str(h, 64), +port || 0, str(batch, 40)));
  ipcMain.on('sonata:netReceive', (_e, url, name, mime) => near.receiveSong(str(url, 300), str(name, 200), str(mime, 40)));
  ipcMain.on('sonata:netLyrics', (_e, h, port, json, batch) => { if (typeof json === 'string' && json.length < 2000000) near.sendLyrics(str(h, 64), +port || 0, json, str(batch, 40)); });
  ipcMain.on('sonata:netCancelSend', (_e, batch, h, port) => near.cancelSend(str(batch, 40), str(h, 64), +port || 0));
  ipcMain.on('sonata:netCancelRecv', (_e, h, port, batch) => near.cancelReceive(str(h, 64), +port || 0, str(batch, 40)));
  ipcMain.handle('sonata:netCard', () => near.card());

  // Jam: the page runs the Jam; requests from phones are passed to it and its answers sent back
  let jamSeq = 0;
  const jamWait = new Map();
  near.onJam = (method, pth, q, body, from) =>
    new Promise((ok) => {
      if (!win || win.isDestroyed() || !pageReady) return ok('{"ok":false,"ended":true}');
      const id = ++jamSeq;
      const t = setTimeout(() => {
        jamWait.delete(id);
        ok('{"ok":false}');
      }, 3000);
      jamWait.set(id, (txt) => {
        clearTimeout(t);
        jamWait.delete(id);
        ok(txt);
      });
      win.webContents.send('sonata:jamReq', { id, method, path: pth, q, body, from });
    });
  ipcMain.on('sonata:jamRes', (_e, id, txt) => {
    const f = jamWait.get(id);
    if (f) f(String(txt || ''));
  });
  ipcMain.handle('sonata:jamShare', (_e, fp, art) => near.share(str(fp, 2000), art instanceof Uint8Array || art instanceof ArrayBuffer ? Buffer.from(art) : null));
  ipcMain.on('sonata:jamTokens', (_e, list) => {
    near.tokens = new Set((Array.isArray(list) ? list : []).map((x) => str(x, 64)).filter(Boolean));
  });
  ipcMain.on('sonata:jamHost', (_e, j) => near.setJam(j && typeof j === 'object' ? { tok: str(j.tok, 64), name: str(j.name, 40) } : null));
  ipcMain.handle('sonata:jamAsk', (_e, method, url, body, ms) => near.ask(method === 'POST' ? 'POST' : 'GET', str(url, 400), body == null ? null : str(body, 2000000), Math.min(8000, +ms || 4000)));
  ipcMain.handle('sonata:netPending', () => near.takePending());
}

app.on('before-quit', () => {
  try {
    tv && tv.stop();
    near && near.close();
  } catch {}
});
app.on('window-all-closed', () => app.quit());
