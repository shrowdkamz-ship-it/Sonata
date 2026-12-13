// Changes the song title stored inside an MP3 file (its ID3 tag).
// Everything else in the tag (artist, album, cover...) is kept as it was.
const fs = require('fs');

const PAD = 2048;
const ss = (b, o) => ((b[o] & 0x7f) << 21) | ((b[o + 1] & 0x7f) << 14) | ((b[o + 2] & 0x7f) << 7) | (b[o + 3] & 0x7f);
const ssB = (n) => Buffer.from([(n >> 21) & 0x7f, (n >> 14) & 0x7f, (n >> 7) & 0x7f, n & 0x7f]);

function readAt(fd, pos, n) {
  const b = Buffer.alloc(n);
  let got = 0;
  while (got < n) {
    const r = fs.readSync(fd, b, got, n - got, pos + got);
    if (!r) break;
    got += r;
  }
  return b.subarray(0, got);
}

function titleFrame(title, ver) {
  let text, enc;
  if (ver === 4) { enc = 3; text = Buffer.from(title, 'utf8'); }
  else { enc = 1; text = Buffer.concat([Buffer.from([0xff, 0xfe]), Buffer.from(title, 'utf16le')]); }
  const size = 1 + text.length, sz = Buffer.alloc(4);
  if (ver === 4) ssB(size).copy(sz); else sz.writeUInt32BE(size);
  return Buffer.concat([Buffer.from('TIT2'), sz, Buffer.from([0, 0, enc]), text]);
}

// Returns 'ok', or 'unsupported' for tags this can't safely edit.
function setTitle(file, title) {
  const fd = fs.openSync(file, 'r+');
  try {
    const len = fs.fstatSync(fd).size;
    const h = readAt(fd, 0, Math.min(10, len));
    let ver = 3, oldTotal = 0, oldBody = 0, frames = Buffer.alloc(0), inPlaceOk = false;
    if (h.length === 10 && h.toString('latin1', 0, 3) === 'ID3') {
      ver = h[3];
      const flags = h[5];
      if (ver !== 3 && ver !== 4) return 'unsupported';
      if (flags & 0x80 && ver === 3) return 'unsupported';
      oldBody = ss(h, 6);
      oldTotal = 10 + oldBody + (flags & 0x10 ? 10 : 0);
      if (oldTotal > len) return 'unsupported';
      const body = readAt(fd, 10, oldBody);
      let p = 0;
      if (flags & 0x40) {
        const es = ver === 4 ? ss(body, 0) : body.readUInt32BE(0) + 4;
        if (es < 0 || es > body.length) return 'unsupported';
        p = es;
      }
      const keep = [];
      while (p + 10 <= body.length) {
        if (body[p] === 0) break;
        const id = body.toString('latin1', p, p + 4);
        const fsz = ver === 4 ? ss(body, p + 4) : body.readUInt32BE(p + 4);
        if (p + 10 + fsz > body.length || !/^[A-Z0-9]{4}$/.test(id)) break;
        if (id !== 'TIT2') keep.push(body.subarray(p, p + 10 + fsz));
        p += 10 + fsz;
      }
      frames = Buffer.concat(keep);
      inPlaceOk = !(flags & 0x10);
    }
    const tit = titleFrame(title, ver), need = tit.length + frames.length;
    const inPlace = inPlaceOk && oldTotal > 0 && need <= oldBody;
    const bodySize = inPlace ? oldBody : need + PAD;
    const tag = Buffer.alloc(10 + bodySize);
    Buffer.from([0x49, 0x44, 0x33, ver, 0, 0]).copy(tag, 0);
    ssB(bodySize).copy(tag, 6);
    tit.copy(tag, 10);
    frames.copy(tag, 10 + tit.length);
    if (inPlace) fs.writeSync(fd, tag, 0, tag.length, 0);
    else {
      const music = readAt(fd, oldTotal, len - oldTotal);
      fs.writeSync(fd, tag, 0, tag.length, 0);
      fs.writeSync(fd, music, 0, music.length, tag.length);
      fs.ftruncateSync(fd, tag.length + music.length);
    }
    const sz = fs.fstatSync(fd).size;
    if (sz >= 128 && readAt(fd, sz - 128, 3).toString('latin1') === 'TAG') {
      const t = Buffer.alloc(30);
      Buffer.from(title, 'latin1').copy(t, 0, 0, 30);
      fs.writeSync(fd, t, 0, 30, sz - 125);
    }
    return 'ok';
  } finally {
    fs.closeSync(fd);
  }
}

module.exports = { setTitle };
