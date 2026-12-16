// The small bridge the page uses to know it's running as Sonata for PC.
const { contextBridge, ipcRenderer } = require('electron');

contextBridge.exposeInMainWorld('SonataPC', {
  version: () => ipcRenderer.sendSync('sonata:version'),
  openUrl: (url) => ipcRenderer.send('sonata:open', String(url)),
  pickFolder: () => ipcRenderer.invoke('sonata:pickFolder'),
  folders: () => ipcRenderer.invoke('sonata:folders'),
  scan: () => ipcRenderer.invoke('sonata:scan'),
  foldersInfo: () => ipcRenderer.invoke('sonata:foldersInfo'),
  addFolder: () => ipcRenderer.invoke('sonata:addFolder'),
  removeFolder: (f) => ipcRenderer.invoke('sonata:removeFolder', String(f)),
  trash: (fp) => ipcRenderer.invoke('sonata:trash', String(fp)),
  tagTitle: (fp, t) => ipcRenderer.invoke('sonata:tagTitle', String(fp), String(t)),
  // the floating bubble: what's playing goes to it, its buttons come back here
  bubble: {
    state: (st) => ipcRenderer.send('sonata:bubState', st),
    on: (cb) => ipcRenderer.on('sonata:bubCmd', (_e, c) => cb(String(c))),
  },
  // Play on TV (cast.js); its events arrive with the Wi-Fi events
  cast: {
    scan: () => ipcRenderer.send('sonata:castScan'),
    select: (id, name) => ipcRenderer.send('sonata:castSelect', String(id), String(name || '')),
    stop: () => ipcRenderer.send('sonata:castStop'),
    volume: (v) => ipcRenderer.send('sonata:castVolume', Number(v)),
    load: (o) => ipcRenderer.send('sonata:castLoad', o),
    cmd: (type, pos) => ipcRenderer.send('sonata:castCmd', String(type), Number(pos) || 0),
    custom: (o) => ipcRenderer.send('sonata:castCustom', o),
  },
  // Jam: the page runs it; these pass messages to and from the other phones
  jam: {
    onRequest: (cb) =>
      ipcRenderer.on('sonata:jamReq', async (_e, r) => {
        let txt = '{"ok":false}';
        try {
          txt = await cb(r);
        } catch {}
        ipcRenderer.send('sonata:jamRes', r.id, String(txt));
      }),
    share: (fp, art) => ipcRenderer.invoke('sonata:jamShare', String(fp), art || null),
    tokens: (list) => ipcRenderer.send('sonata:jamTokens', list),
    host: (j) => ipcRenderer.send('sonata:jamHost', j || null),
    ask: (method, url, body, ms) => ipcRenderer.invoke('sonata:jamAsk', method, String(url), body == null ? null : String(body), ms),
  },
  // the window: full screen and Sonata's own minimize / expand / close buttons
  win: {
    on: (cb) => ipcRenderer.on('sonata:win', (_e, st) => cb(st)),
    minimize: () => ipcRenderer.send('sonata:winMin'),
    full: (on) => ipcRenderer.send('sonata:winFull', !!on),
    close: () => ipcRenderer.send('sonata:winClose'),
  },
  // Connect: friends and songs over the Wi-Fi
  net: {
    on: (cb) => {
      ipcRenderer.on('sonata:net', (_e, m) => {
        try {
          cb(m);
        } catch {}
      });
      ipcRenderer.send('sonata:netReady');
    },
    start: () => ipcRenderer.send('sonata:netStart'),
    stop: () => ipcRenderer.send('sonata:netStop'),
    setProfile: (p) => ipcRenderer.send('sonata:netProfile', p),
    setVisible: (on) => ipcRenderer.send('sonata:netVisible', !!on),
    sendFriend: (h, port) => ipcRenderer.send('sonata:netFriend', String(h), Number(port)),
    sendSong: (fp, h, port, meta) => ipcRenderer.send('sonata:netSendSong', String(fp), String(h), Number(port), meta),
    sendSongs: (list, h, port, batch) => ipcRenderer.send('sonata:netSendSongs', list, String(h), Number(port), String(batch)),
    receiveSong: (url, name, mime) => ipcRenderer.send('sonata:netReceive', String(url), String(name), String(mime)),
    sendLyrics: (h, port, json, batch) => ipcRenderer.send('sonata:netLyrics', String(h), Number(port), String(json), String(batch)),
    cancelSend: (batch, h, port) => ipcRenderer.send('sonata:netCancelSend', String(batch), String(h), Number(port)),
    cancelReceive: (h, port, batch) => ipcRenderer.send('sonata:netCancelRecv', String(h), Number(port), String(batch)),
    card: () => ipcRenderer.invoke('sonata:netCard'),
    takePending: () => ipcRenderer.invoke('sonata:netPending'),
  },
});
