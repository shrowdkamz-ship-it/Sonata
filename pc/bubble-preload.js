// The floating Sonata bubble (pc/app/bubble.html): what it may ask the main window to do.
const { contextBridge, ipcRenderer } = require('electron');

contextBridge.exposeInMainWorld('Bub', {
  // the song, the lyric line, like / playing, and whether it's a bubble or the bar
  on: (cb) => ipcRenderer.on('bub:state', (_e, st) => cb(st)),
  // toggle, next, prev, like, open (Sonata), bar (open the bar), bubble (fold back)
  cmd: (c) => ipcRenderer.send('bub:cmd', String(c)),
  // dragging the bubble around the screen
  drag: (phase, x, y) => ipcRenderer.send('bub:drag', String(phase), Number(x), Number(y)),
});

// The shrink into the bubble (pc/app/shrink.html): the picture of Sonata and where it shrinks to
contextBridge.exposeInMainWorld('Shr', {
  on: (cb) => {
    ipcRenderer.on('shr:go', (_e, d) => cb('go', d));
    ipcRenderer.on('shr:run', () => cb('run'));
  },
  ready: () => ipcRenderer.send('shr:ready'),
  done: () => ipcRenderer.send('shr:done'),
});
