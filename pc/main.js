// Sonata for PC: the window, the app files, and a few things the page can't do by itself.
const { app, BrowserWindow, protocol, net, session, shell, ipcMain, dialog, Notification } = require('electron');
const path = require('path');
const fs = require('fs');
const { pathToFileURL } = require('url');
const { Net, onLan } = require('./net');
const { Cast } = require('./cast');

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
    },
  });
  win.removeMenu();
  if (s.max) win.setFullScreen(true);
  win.once('ready-to-show', () => win.show());
  win.on('close', saveState);
  win.on('focus', () => win.flashFrame(false));

  // The window's expand (maximize) button fills the whole screen, over the taskbar too.
  // Moving the mouse to the top edge shows Sonata's own minimize / expand / close buttons (pc/app/index.html, #wbar).
  win.on('maximize', () => {
    win.setFullScreen(true);
  });
  const fsTell = () => {
    if (!win.isDestroyed()) win.webContents.send('sonata:win', { full: win.isFullScreen() });
  };
  win.on('enter-full-screen', fsTell);
  win.on('leave-full-screen', () => {
    // coming back from full screen lands on a normal window, not a maximized one (that would go full screen again)
    if (win.isMaximized()) win.unmaximize();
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
    const r = await dialog.showOpenDialog(win, { title: 'Choose your music folder', buttonLabel: 'Use this folder', properties: ['openDirectory'] });
    if (r.canceled || !r.filePaths[0]) return null;
    roots = [r.filePaths[0]];
    saveRoots();
    return r.filePaths[0];
  });
  ipcMain.handle('sonata:folders', () => roots.slice());
  // several music folders: the first one's songs keep their names; songs from the others start with the folder's name
  ipcMain.handle('sonata:foldersInfo', () => roots.map((r) => ({ path: r, ok: fs.existsSync(r) })));
  ipcMain.handle('sonata:addFolder', async () => {
    const r = await dialog.showOpenDialog(win, { title: 'Add a music folder', buttonLabel: 'Add this folder', properties: ['openDirectory'] });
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

  wifi();

  ipcMain.on('sonata:winMin', () => win && win.minimize());
  ipcMain.on('sonata:winFull', (_e, on) => win && win.setFullScreen(!!on));
  ipcMain.on('sonata:winClose', () => win && win.close());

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

  ipcMain.on('sonata:version', (e) => {
    e.returnValue = app.getVersion();
  });
  ipcMain.on('sonata:open', (_e, url) => {
    if (typeof url === 'string' && /^https:\/\//.test(url)) shell.openExternal(url);
  });

  createWindow();
});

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
        const g = p.song || {};
        title = `${who} wants to send you a song`;
        body = `\u201c${String(g.t || g.n || 'A song').slice(0, 80)}\u201d \u00b7 Click to open Sonata and accept`;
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
  ipcMain.on('sonata:netReceive', (_e, url, name, mime) => near.receiveSong(str(url, 300), str(name, 200), str(mime, 40)));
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
  ipcMain.handle('sonata:jamAsk', (_e, method, url, body, ms) => near.ask(method === 'POST' ? 'POST' : 'GET', str(url, 400), body == null ? null : str(body, 200000), Math.min(8000, +ms || 4000)));
  ipcMain.handle('sonata:netPending', () => near.takePending());
}

app.on('before-quit', () => {
  try {
    tv && tv.stop();
    near && near.close();
  } catch {}
});
app.on('window-all-closed', () => app.quit());
