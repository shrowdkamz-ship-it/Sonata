// Sonata for PC: the window, the app files, and a few things the page can't do by itself.
const { app, BrowserWindow, protocol, net, session, shell, ipcMain } = require('electron');
const path = require('path');
const fs = require('fs');
const { pathToFileURL } = require('url');

// The app's own pages are served from app://sonata/, which behaves like a normal secure website
// (saved data, folder access and online lyrics all work), but everything comes from inside the app.
protocol.registerSchemesAsPrivileged([
  { scheme: 'app', privileges: { standard: true, secure: true, supportFetchAPI: true, stream: true, corsEnabled: true } },
]);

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
    fs.writeFileSync(STATE(), JSON.stringify({ ...b, max: win.isMaximized() }));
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
  if (s.max) win.maximize();
  win.once('ready-to-show', () => win.show());
  win.on('close', saveState);

  // Links to websites open in the normal browser, never inside Sonata.
  win.webContents.setWindowOpenHandler(({ url }) => {
    if (/^https:\/\//.test(url)) shell.openExternal(url);
    return { action: 'deny' };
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

  ipcMain.on('sonata:version', (e) => {
    e.returnValue = app.getVersion();
  });
  ipcMain.on('sonata:open', (_e, url) => {
    if (typeof url === 'string' && /^https:\/\//.test(url)) shell.openExternal(url);
  });

  createWindow();
});

app.on('window-all-closed', () => app.quit());
