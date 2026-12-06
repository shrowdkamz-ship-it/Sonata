// The small bridge the page uses to know it's running as Sonata for PC.
const { contextBridge, ipcRenderer } = require('electron');

contextBridge.exposeInMainWorld('SonataPC', {
  version: () => ipcRenderer.sendSync('sonata:version'),
  openUrl: (url) => ipcRenderer.send('sonata:open', String(url)),
  pickFolder: () => ipcRenderer.invoke('sonata:pickFolder'),
  folders: () => ipcRenderer.invoke('sonata:folders'),
  scan: () => ipcRenderer.invoke('sonata:scan'),
  trash: (fp) => ipcRenderer.invoke('sonata:trash', String(fp)),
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
    receiveSong: (url, name, mime) => ipcRenderer.send('sonata:netReceive', String(url), String(name), String(mime)),
    card: () => ipcRenderer.invoke('sonata:netCard'),
    takePending: () => ipcRenderer.invoke('sonata:netPending'),
  },
});
