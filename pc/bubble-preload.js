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
