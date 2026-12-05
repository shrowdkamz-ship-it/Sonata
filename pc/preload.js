// The small bridge the page uses to know it's running as Sonata for PC.
const { contextBridge, ipcRenderer } = require('electron');

contextBridge.exposeInMainWorld('SonataPC', {
  version: () => ipcRenderer.sendSync('sonata:version'),
  openUrl: (url) => ipcRenderer.send('sonata:open', String(url)),
  pickFolder: () => ipcRenderer.invoke('sonata:pickFolder'),
  folders: () => ipcRenderer.invoke('sonata:folders'),
  scan: () => ipcRenderer.invoke('sonata:scan'),
});
