// Sonata for PC: talking to Sonata phones (and other PCs) on the same Wi-Fi.
// It speaks the same language as the phone app (android/.../Nearby.java):
//  - it shows up on the Wi-Fi as a "_sonata._tcp" service, the way printers and TVs do (mDNS, written by hand here),
//  - it runs a tiny web server on port 47331 (or the next free one up to 47340) that answers
//    "who are you?" (/hello), "I added you as a friend" (/friend), "I want to send you a song" (/offer),
//    and hands out songs this PC offered (/song/<secret>).
const dgram = require('dgram');
const http = require('http');
const os = require('os');
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');

const MDNS_IP = '224.0.0.251';
const MDNS_PORT = 5353;
const SVC = '_sonata._tcp.local';
const META = '_services._dns-sd._udp.local';
const T = { A: 1, PTR: 12, TXT: 16, AAAA: 28, SRV: 33, ANY: 255 };

/* ---------- DNS messages, by hand ---------- */
function encName(name) {
  const parts = name.replace(/\.$/, '').split('.');
  const bufs = parts.map((p) => {
    const b = Buffer.from(p, 'utf8').subarray(0, 63);
    return Buffer.concat([Buffer.from([b.length]), b]);
  });
  return Buffer.concat([...bufs, Buffer.from([0])]);
}
function readName(buf, off) {
  const labels = [];
  let jumped = false, end = off, guard = 0;
  while (guard++ < 128) {
    if (off >= buf.length) throw new Error('bad name');
    const len = buf[off];
    if (len === 0) {
      if (!jumped) end = off + 1;
      break;
    }
    if ((len & 0xc0) === 0xc0) {
      if (!jumped) end = off + 2;
      off = ((len & 0x3f) << 8) | buf[off + 1];
      jumped = true;
      continue;
    }
    labels.push(buf.toString('utf8', off + 1, off + 1 + len));
    off += 1 + len;
  }
  return { name: labels.join('.'), end };
}
function parse(buf) {
  const qd = buf.readUInt16BE(4), an = buf.readUInt16BE(6), ns = buf.readUInt16BE(8), ar = buf.readUInt16BE(10);
  const msg = { id: buf.readUInt16BE(0), resp: !!(buf[2] & 0x80), qs: [], rrs: [] };
  let off = 12;
  for (let i = 0; i < qd; i++) {
    const n = readName(buf, off);
    off = n.end;
    msg.qs.push({ name: n.name, type: buf.readUInt16BE(off), qu: !!(buf.readUInt16BE(off + 2) & 0x8000) });
    off += 4;
  }
  for (let i = 0; i < an + ns + ar; i++) {
    const n = readName(buf, off);
    off = n.end;
    const type = buf.readUInt16BE(off), ttl = buf.readUInt32BE(off + 4), len = buf.readUInt16BE(off + 8);
    const d = off + 10;
    const rr = { name: n.name, type, ttl };
    try {
      if (type === T.A) rr.data = [...buf.subarray(d, d + 4)].join('.');
      else if (type === T.PTR) rr.data = readName(buf, d).name;
      else if (type === T.SRV) rr.data = { port: buf.readUInt16BE(d + 4), target: readName(buf, d + 6).name };
      else if (type === T.TXT) {
        const kv = {};
        let p = d;
        while (p < d + len) {
          const l = buf[p];
          const s = buf.toString('utf8', p + 1, p + 1 + l);
          const eq = s.indexOf('=');
          if (eq > 0) kv[s.slice(0, eq)] = s.slice(eq + 1);
          p += 1 + l;
        }
        rr.data = kv;
      }
    } catch {}
    msg.rrs.push(rr);
    off = d + len;
  }
  return msg;
}
function rr(name, type, ttl, data, flush) {
  const head = Buffer.alloc(10);
  head.writeUInt16BE(type, 0);
  head.writeUInt16BE(flush ? 0x8001 : 1, 2);
  head.writeUInt32BE(ttl, 4);
  head.writeUInt16BE(data.length, 8);
  return Buffer.concat([encName(name), head, data]);
}
function msgOf({ id = 0, resp, qs = [], ans = [], add = [] }) {
  const h = Buffer.alloc(12);
  h.writeUInt16BE(id, 0);
  h.writeUInt16BE(resp ? 0x8400 : 0, 2);
  h.writeUInt16BE(qs.length, 4);
  h.writeUInt16BE(ans.length, 6);
  h.writeUInt16BE(add.length, 10);
  const q = qs.map(([n, t]) => {
    const b = Buffer.alloc(4);
    b.writeUInt16BE(t, 0);
    b.writeUInt16BE(1, 2);
    return Buffer.concat([encName(n), b]);
  });
  return Buffer.concat([h, ...q, ...ans, ...add]);
}

/* ---------- this computer's addresses ---------- */
// Virtual network cards (Hyper-V, WSL, VirtualBox, VPNs) can't be reached from a phone, so they come last.
const VIRTUAL = /vEthernet|VirtualBox|VMware|Hyper-V|WSL|Loopback|Bluetooth|Tailscale|ZeroTier|docker|vbox|tun|tap/i;
function addrs() {
  const out = [];
  const nis = os.networkInterfaces();
  for (const name of Object.keys(nis)) {
    for (const a of nis[name] || []) {
      if (a.family !== 'IPv4' && a.family !== 4) continue;
      if (a.internal || a.address.startsWith('169.254.')) continue;
      out.push({ name, ip: a.address, mask: a.netmask, virt: VIRTUAL.test(name) });
    }
  }
  const pri = (x) => (x.virt ? 2 : /wi-?fi|wlan|wireless/i.test(x.name) ? 0 : 1);
  return out.sort((a, b) => pri(a) - pri(b));
}
const ipNum = (ip) => ip.split('.').reduce((n, x) => (n * 256 + (+x || 0)) >>> 0, 0);
function sameNet(a, ip) {
  try {
    const m = ipNum(a.mask);
    return (ipNum(a.ip) & m) === (ipNum(ip) & m);
  } catch {
    return false;
  }
}
const clean = (ip) => String(ip || '').replace(/^::ffff:/, '');
// an address on the same network as this PC (a phone or TV nearby), never somewhere on the internet
const onLan = (ip) => {
  ip = clean(ip).replace(/^\[|\]$/g, '');
  if (/^(10\.|192\.168\.|172\.(1[6-9]|2\d|3[01])\.|169\.254\.)/.test(ip)) return true;
  return /^\d+\.\d+\.\d+\.\d+$/.test(ip) && addrs().some((a) => sameNet(a, ip));
};

class Net {
  constructor({ emit, notify, songAllowed, saveDir, typeOf }) {
    this.emit = emit; // (event object) => sends it to the page
    this.notify = notify; // (event object) => Windows notification when Sonata isn't in front
    this.songAllowed = songAllowed;
    this.saveDir = saveDir;
    this.typeOf = typeOf;
    this.me = {};
    this.visible = false;
    this.looking = false;
    this.found = new Map(); // instance name -> { p, seen }
    this.cache = { srv: new Map(), txt: new Map(), a: new Map() };
    this.offered = new Map(); // secret -> { fp, name }
    this.offerSeen = new Map(); // sender + batch -> when we last asked
    this.batchToks = new Map(); // batch of songs sent -> its secrets (so Cancel can call them off)
    this.streams = new Map(); // secret -> the reply carrying that song right now
    this.recvCur = null; // the download in progress
    // Jam and Play on TV: this PC's songs get a number (phones only understand numbers), and only someone
    // who knows the Jam's (or the TV's) secret code can fetch them
    this.shares = new Map(); // number -> { fp, art }
    this.shareOf = new Map(); // file path -> number
    this.nextShare = 100000 + Math.floor(Math.random() * 800000);
    this.tokens = new Set(); // Jam codes this PC is part of
    this.castTok = null;
    this.jam = null; // { tok, name } while hosting (announced on the Wi-Fi)
    this.onJam = null; // (method, path, query, body, from) => Promise<string>: the page answers Jam requests
    this.pending = [];
    this.listeners = new Set(); // other mDNS users (Play on TV looks for Chromecasts)
    this.port = -1;
    this.server = null;
    this.sock = null;
    this.sendQ = Promise.resolve();
  }

  /* ---------- the little web server ---------- */
  async listen() {
    if (this.server) return this.port;
    const tryPort = (p) =>
      new Promise((ok) => {
        const s = http.createServer((q, r) => this.handle(q, r));
        s.once('error', () => ok(null));
        s.listen(p, '0.0.0.0', () => ok(s));
      });
    for (let p = 47331; p < 47341 && !this.server; p++) {
      const s = await tryPort(p);
      if (s) {
        this.server = s;
        this.port = p;
      }
    }
    if (!this.server) {
      const s = await tryPort(0);
      if (s) {
        this.server = s;
        this.port = s.address().port;
      }
    }
    return this.port;
  }

  handle(req, res) {
    const from = clean(req.socket.remoteAddress);
    const url = req.url || '/';
    const json = (o, code = 200) => {
      const b = Buffer.from(JSON.stringify(o));
      res.writeHead(code, { 'Content-Type': 'application/json', 'Content-Length': b.length, Connection: 'close' });
      res.end(b);
    };
    if (req.method === 'GET' && url.startsWith('/song/')) return this.serveSong(url.slice(6), res);
    if (req.method === 'GET' && url.startsWith('/cover/')) {
      // the cover the sender sees, sent on its own (covers set by hand aren't inside the song file)
      const o = this.offered.get(String(url.slice(7)).replace(/[^A-Za-z0-9]/g, ''));
      if (!o || !o.cover) {
        res.writeHead(404, { Connection: 'close' });
        return res.end();
      }
      res.writeHead(200, { 'Content-Type': 'image/jpeg', 'Content-Length': o.cover.length, Connection: 'close' });
      return res.end(o.cover);
    }
    if (/^\/(jam|cast)\/(file|art)\//.test(url)) return this.serveShare(url.split('?')[0], req.headers.range, res);
    if (req.method === 'GET' && url.startsWith('/hello')) return json(this.me);
    const chunks = [];
    let size = 0;
    req.on('data', (c) => {
      size += c.length;
      if (size > (url.startsWith("/jam/") || url.startsWith("/lyrics") ? 2000000 : url.startsWith("/offer") ? 400000 : 65536)) req.destroy(); // a Jam handover carries the whole list (with lyrics)
      else chunks.push(c);
    });
    req.on('end', () => {
      let p = {};
      try {
        p = JSON.parse(Buffer.concat(chunks).toString('utf8') || '{}');
      } catch {}
      if (!p || typeof p !== 'object') p = {};
      p.h = from;
      if (req.method === 'POST' && url.startsWith('/friend')) {
        this.send({ t: 'friendreq', p });
        return json(this.me);
      }
      if (req.method === 'POST' && url.startsWith('/lyrics')) {
        // lyrics and timing only (no songs), from a friend or your own phone: the app matches them to songs here
        this.send({ t: 'lyrics', p });
        return json({});
      }
      if (req.method === 'POST' && url.startsWith('/xcancel')) {
        // the friend you're sending to (or receiving from) pressed Cancel
        this.send({ t: 'xcancel', p });
        return json({});
      }
      if (req.method === 'POST' && url.startsWith('/offer')) {
        // the sender retries when it can't hear back; only ask once per batch of songs
        const first = p.song && typeof p.song === 'object' ? p.song : {};
        const key = String(p.i || p.h) + '|' + (p.batch ? String(p.batch) : String(first.n || ''));
        const now = Date.now(), keep = p.batch ? 600000 : 90000, seen = this.offerSeen.get(key);
        for (const [k, t] of this.offerSeen) if (now - t > 600000) this.offerSeen.delete(k);
        if (!seen || now - seen > keep) {
          this.offerSeen.set(key, now);
          this.send({ t: 'offer', p });
        }
        return json({});
      }
      if (url.startsWith('/jam/invite') && req.method === 'POST') {
        this.send({ t: 'jaminvite', p });
        return json({ ok: true });
      }
      if (url.startsWith('/jam/')) {
        if (!this.onJam) return json({ ok: false, ended: true });
        const raw = Buffer.concat(chunks).toString('utf8');
        const [pth, q = ''] = url.split('?');
        return this.onJam(req.method, pth, q, raw, from).then(
          (txt) => {
            const b = Buffer.from(txt || '{"ok":false}');
            res.writeHead(200, { 'Content-Type': 'application/json', 'Content-Length': b.length, Connection: 'close' });
            res.end(b);
          },
          () => json({ ok: false })
        );
      }
      json({});
    });
  }

  serveSong(tok, res) {
    const o = this.offered.get(String(tok).replace(/[^A-Za-z0-9]/g, ''));
    let st = null;
    try {
      if (o && this.songAllowed(o.fp)) st = fs.statSync(o.fp);
    } catch {}
    if (!st) {
      res.writeHead(404, { 'Content-Length': 0, Connection: 'close' });
      return res.end();
    }
    const tk = String(tok).replace(/[^A-Za-z0-9]/g, ''), size = st.size;
    this.send({ t: 'sending', tok: tk, name: o.name || '', pct: 0 });
    res.writeHead(200, { 'Content-Type': 'application/octet-stream', 'Content-Length': size, Connection: 'close' });
    let sent = 0, last = 0;
    const rs = fs.createReadStream(o.fp).on('error', () => res.destroy());
    this.streams.set(tk, res);
    res.on('close', () => this.streams.delete(tk));
    rs.on('data', (c) => {
      if (!this.offered.has(tk)) { // you pressed Cancel
        rs.destroy();
        return res.destroy();
      }
      sent += c.length;
      if (size > 0 && sent - last > 256 * 1024 && sent < size) {
        last = sent;
        this.send({ t: 'sending', tok: tk, pct: Math.floor((sent * 100) / size) });
      }
    });
    res.on('finish', () => this.send({ t: 'sending', tok: tk, pct: 100, done: true }));
    rs.pipe(res);
  }

  /* ---------- songs for the Jam and the TV ---------- */
  share(fp, art) {
    if (!this.songAllowed(fp)) return 0;
    let id = this.shareOf.get(fp);
    if (!id) {
      id = this.nextShare++;
      this.shareOf.set(fp, id);
    }
    const old = this.shares.get(id);
    this.shares.set(id, { fp, art: art && art.length ? Buffer.from(art) : old ? old.art : null });
    return id;
  }
  serveShare(p, range, res) {
    const [, kind, what, tok, idS] = p.split('/');
    const ok = kind === 'cast' ? tok && tok === this.castTok : this.tokens.has(tok);
    const sh = ok ? this.shares.get(Number(String(idS || '').replace(/\D/g, ''))) : null;
    const no = () => {
      res.writeHead(404, { 'Content-Length': 0, Connection: 'close' });
      res.end();
    };
    if (!sh) return no();
    const cors = { 'Access-Control-Allow-Origin': '*', Connection: 'close' };
    if (what === 'art') {
      if (!sh.art) return no();
      res.writeHead(200, { ...cors, 'Content-Type': 'image/jpeg', 'Content-Length': sh.art.length });
      return res.end(sh.art);
    }
    let st;
    try {
      if (!this.songAllowed(sh.fp)) return no();
      st = fs.statSync(sh.fp);
    } catch {
      return no();
    }
    const type = this.typeOf ? this.typeOf(sh.fp) : 'audio/mpeg';
    const m = /bytes=(\d*)-(\d*)/.exec(range || '');
    let start = 0, end = st.size - 1, partial = false;
    if (m && st.size > 0) {
      partial = true;
      if (m[1] === '') start = Math.max(0, st.size - Number(m[2]));
      else {
        start = Number(m[1]);
        if (m[2] !== '') end = Math.min(Number(m[2]), st.size - 1);
      }
      if (start >= st.size || start > end) {
        res.writeHead(416, { ...cors, 'Content-Range': `bytes */${st.size}`, 'Content-Length': 0 });
        return res.end();
      }
    }
    const h = { ...cors, 'Content-Type': type, 'Accept-Ranges': 'bytes', 'Content-Length': end - start + 1 };
    if (partial) h['Content-Range'] = `bytes ${start}-${end}/${st.size}`;
    res.writeHead(partial ? 206 : 200, h);
    fs.createReadStream(sh.fp, { start, end }).on('error', () => res.destroy()).pipe(res);
  }
  // Asks another Sonata on the Wi-Fi something for the page (Jam). Only addresses on the local network.
  ask(method, url, body, ms = 4000) {
    return new Promise((ok) => {
      let u;
      try {
        u = new URL(url);
      } catch {
        return ok({ ok: false });
      }
      if (u.protocol !== 'http:' || !/^\/jam\//.test(u.pathname) || !onLan(u.hostname)) return ok({ ok: false });
      const b = body ? Buffer.from(body) : null;
      const r = http.request(u, { method, timeout: ms, headers: b ? { 'Content-Type': 'application/json', 'Content-Length': b.length } : {} }, (res) => {
        const c = [];
        res.on('data', (d) => c.push(d));
        res.on('end', () => ok({ ok: res.statusCode === 200, status: res.statusCode, text: Buffer.concat(c).toString('utf8') }));
      });
      r.on('timeout', () => r.destroy());
      r.on('error', () => ok({ ok: false }));
      r.end(b || undefined);
    });
  }
  setJam(j) {
    this.jam = j && j.tok ? { tok: String(j.tok), name: String(j.name || '') } : null;
    if (this.me.i && this.port > 0) {
      if (this.jam || this.visible) this.setVisible(this.visible, true);
      else this.announce(false);
    }
  }

  /* ---------- talking to other phones ---------- */
  post(host, port, where, p, ms = 5000) {
    return new Promise((ok) => {
      const body = Buffer.from(JSON.stringify(p));
      const r = http.request({ host, port, path: where, method: 'POST', timeout: ms, headers: { 'Content-Type': 'application/json', 'Content-Length': body.length } }, (res) => {
        res.resume();
        res.on('end', () => ok(res.statusCode === 200));
      });
      r.on('timeout', () => r.destroy());
      r.on('error', () => ok(false));
      r.end(body);
    });
  }

  async sendFriend(host, port) {
    if (!host || !(port > 0)) return;
    await this.listen();
    await this.post(host, port, '/friend', { ...this.me, port: this.port }, 4000);
  }

  async offerSong(fp, meta, host, port) {
    let ok = false;
    try {
      if (!this.songAllowed(fp)) throw new Error('not a song in your music folder');
      await this.listen();
      const tok = crypto.randomBytes(16).toString('hex');
      this.offered.set(tok, { fp, name: meta && meta.t });
      ok = await this.post(host, port, '/offer', { ...this.me, port: this.port, tok, song: meta });
    } catch {}
    this.send({ t: 'offered', ok });
  }

  // Offers several songs at once. The batch id stays the same when the page retries, so the friend is only asked once.
  async offerSongs(list, host, port, batch) {
    let ok = false;
    try {
      await this.listen();
      const songs = [];
      for (const x of list.slice(0, 200)) {
        if (!x || !this.songAllowed(x.fp)) continue;
        const tok = crypto.randomBytes(16).toString('hex');
        let cover = null;
        try {
          if (typeof x.cover === 'string' && x.cover.length < 3000000) cover = Buffer.from(x.cover, 'base64');
        } catch {}
        this.offered.set(tok, { fp: x.fp, name: x.meta && x.meta.t, cover: cover && cover.length ? cover : null });
        if (batch) {
          const b = String(batch);
          if (!this.batchToks.has(b)) this.batchToks.set(b, []);
          this.batchToks.get(b).push(tok);
        }
        songs.push({ ...(x.meta || {}), tok });
      }
      if (songs.length) ok = await this.post(host, port, '/offer', { ...this.me, port: this.port, batch: String(batch || ''), songs, song: songs[0], tok: songs[0].tok }, 8000);
    } catch {}
    this.send({ t: 'offered', ok, batch: String(batch || '') });
  }

  // Downloads a song a friend sent into <music folder>\Sonata, reporting progress as "recv" events.
  receiveSong(url, fileName, mime) {
    if (!/^http:\/\/(\[[0-9a-fA-F:.]+\]|[0-9.]+):\d{1,5}\/song\/[0-9a-f]{16,40}$/.test(String(url))) return;
    let failed = false;
    const fail = (tmp) => {
      if (failed) return;
      failed = true;
      const cancelled = !!(cur && cur.cancelled);
      if (this.recvCur === cur) this.recvCur = null;
      if (tmp) setTimeout(() => fs.promises.unlink(tmp).catch(() => {}), 300); // after the file is closed
      this.send({ t: 'recv', done: true, ok: false, cancelled });
    };
    const cur = { req: null, out: null, cancelled: false, fail: null, tmp: null };
    const { dir, root } = this.saveDir();
    let name = String(fileName || 'song').replace(/[\\/:*?"<>|\x00-\x1f]/g, '_').replace(/^[. ]+|[. ]+$/g, '').slice(0, 150) || 'song';
    if (!/\.(mp3|m4a|aac|wav|flac|ogg|opus)$/i.test(name)) name += { 'audio/mp4': '.m4a', 'audio/aac': '.aac', 'audio/wav': '.wav', 'audio/flac': '.flac', 'audio/ogg': '.ogg' }[mime] || '.mp3';
    try {
      fs.mkdirSync(dir, { recursive: true });
    } catch {
      return fail();
    }
    const ext = path.extname(name), base = name.slice(0, -ext.length);
    let target = path.join(dir, name);
    for (let k = 2; fs.existsSync(target) && k < 999; k++) target = path.join(dir, `${base} (${k})${ext}`);
    const tmp = target + '.part';
    const r = http.get(url, { timeout: 15000 }, (res) => {
      if (res.statusCode !== 200) {
        res.resume();
        return fail();
      }
      const total = +res.headers['content-length'] || 0;
      let got = 0, last = 0;
      const out = fs.createWriteStream(tmp);
      cur.out = out;
      cur.tmp = tmp;
      res.on('data', (c) => {
        got += c.length;
        if (total > 0 && got - last > 256 * 1024) {
          last = got;
          this.send({ t: 'recv', pct: Math.floor((got * 100) / total) });
        }
      });
      res.on('aborted', () => out.destroy(new Error('cut off')));
      out.on('error', () => fail(tmp));
      res.pipe(out);
      out.on('finish', async () => {
        if (total > 0 && got < total) return fail(tmp);
        try {
          if (cur.cancelled) return fail(tmp);
          if (this.recvCur === cur) this.recvCur = null;
          await fs.promises.rename(tmp, target);
          const st = await fs.promises.stat(target);
          const nm = path.basename(target);
          const entry = root ? { fp: target, name: nm, rel: path.relative(root, target).split(path.sep).join('/'), size: st.size, mtime: Math.round(st.mtimeMs) } : null;
          const cover = await this.fetchCover(url.replace('/song/', '/cover/'));
          this.send({ t: 'recv', done: true, ok: true, name: nm, where: dir, entry, cover });
        } catch {
          fail(tmp);
        }
      });
    });
    cur.req = r;
    cur.fail = fail;
    this.recvCur = cur;
    r.on('timeout', () => r.destroy());
    r.on('error', () => fail(tmp));
  }

  // Send lyrics and their timing (no songs) to a friend's Sonata, reporting a "lysent" event.
  async sendLyrics(host, port, json, batch) {
    let ok = false;
    try {
      if (host && port > 0) ok = await this.post(host, port, '/lyrics', JSON.parse(json), 15000);
    } catch {}
    this.send({ t: 'lysent', ok, batch: String(batch || '') });
  }

  // Cancel while sending: the friend can't fetch the rest of that batch (a song on its way stops), and is told.
  cancelSend(batch, host, port) {
    const b = String(batch || ''), L = this.batchToks.get(b) || [];
    this.batchToks.delete(b);
    for (const t of L) {
      this.offered.delete(t);
      const r = this.streams.get(t);
      if (r) r.destroy();
    }
    if (host && port > 0) this.post(host, port, '/xcancel', { batch: b, by: 'send', i: this.me.i, n: this.me.n }, 4000);
  }

  // Cancel while receiving: the download stops (its unfinished file is deleted), and the sender is told.
  cancelReceive(host, port, batch) {
    const c = this.recvCur;
    if (c) {
      c.cancelled = true;
      try {
        if (c.req) c.req.destroy();
        if (c.out) c.out.destroy();
      } catch {}
      if (c.fail) c.fail(c.tmp); // reports it and deletes the unfinished file
    }
    if (host && port > 0) this.post(host, port, '/xcancel', { batch: String(batch || ''), by: 'recv', i: this.me.i, n: this.me.n }, 4000);
  }

  // The sender's cover for a song we just got, as base64 ('' when there is none). Never waits long.
  fetchCover(url) {
    return new Promise((done) => {
      const r = http.get(url, { timeout: 4000 }, (res) => {
        if (res.statusCode !== 200) {
          res.resume();
          return done('');
        }
        const parts = [];
        let n = 0;
        res.on('data', (c) => {
          n += c.length;
          if (n > 3000000) return r.destroy();
          parts.push(c);
        });
        res.on('end', () => done(Buffer.concat(parts).toString('base64')));
        res.on('error', () => done(''));
      });
      r.on('timeout', () => r.destroy());
      r.on('error', () => done(''));
      r.on('close', () => done(''));
    });
  }

  /* ---------- events to the page ---------- */
  send(m) {
    const ask = m.t === 'offer' || m.t === 'friendreq' || m.t === 'jaminvite';
    const delivered = this.emit(m);
    if (!delivered && ask) {
      this.pending.push(m);
      while (this.pending.length > 12) this.pending.shift();
    }
    if (ask) this.notify(m);
  }
  takePending() {
    const a = this.pending;
    this.pending = [];
    return a;
  }

  /* ---------- our card (for the QR code) ---------- */
  host() {
    const a = addrs();
    return a.length ? a[0].ip : '';
  }
  async card() {
    await this.listen();
    return { ...this.me, h: this.host(), port: this.port };
  }

  /* ---------- mDNS: being visible and looking for people ---------- */
  async mdns() {
    if (this.sock) return true;
    const s = dgram.createSocket({ type: 'udp4', reuseAddr: true });
    const ok = await new Promise((done) => {
      s.once('error', () => done(false));
      s.bind(MDNS_PORT, '0.0.0.0', () => done(true));
    });
    if (!ok) {
      try {
        s.close();
      } catch {}
      return false;
    }
    s.on('error', () => {});
    try {
      s.setMulticastTTL(255);
      s.setMulticastLoopback(true);
    } catch {}
    this.sock = s;
    this.joined = new Set();
    this.join();
    s.on('message', (b, ri) => {
      try {
        this.onPacket(parse(b), ri);
      } catch {}
    });
    // Wi-Fi changes (laptop moved, network card woke up): join the new ones
    this.joinT = setInterval(() => this.join(), 15000);
    return true;
  }
  join() {
    if (!this.sock) return;
    for (const a of addrs()) {
      if (this.joined.has(a.ip)) continue;
      try {
        this.sock.addMembership(MDNS_IP, a.ip);
        this.joined.add(a.ip);
      } catch {}
    }
  }
  // Sends one packet out of every network card, one card at a time (the "which card" setting is shared).
  out(build, to) {
    this.sendQ = this.sendQ.then(async () => {
      if (!this.sock) return;
      const list = to ? addrs().filter((a) => sameNet(a, to.address)).slice(0, 1) : addrs();
      for (const a of list.length ? list : addrs().slice(0, 1)) {
        const pkt = build(a.ip);
        if (!pkt) continue;
        await new Promise((ok) => {
          try {
            if (!to) this.sock.setMulticastInterface(a.ip);
            this.sock.send(pkt, to ? to.port : MDNS_PORT, to ? to.address : MDNS_IP, () => ok());
          } catch {
            ok();
          }
        });
      }
    }).catch(() => {});
    return this.sendQ;
  }

  inst() {
    return `Sonata-${this.me.i}.${SVC}`;
  }
  hostName() {
    return `sonata-${this.me.i}-pc.local`;
  }
  records(ip, ttl) {
    const txt = Buffer.concat(
      Object.entries({ i: this.me.i, n: this.me.n || 'Someone', c: this.me.c || '#c9c2ff', ...(this.jam ? { j: this.jam.tok, jn: this.jam.name } : {}) }).map(([k, v]) => {
        const b = Buffer.from(`${k}=${v}`, 'utf8').subarray(0, 255);
        return Buffer.concat([Buffer.from([b.length]), b]);
      })
    );
    const srv = Buffer.alloc(6);
    srv.writeUInt16BE(0, 0);
    srv.writeUInt16BE(0, 2);
    srv.writeUInt16BE(this.port, 4);
    return {
      ptr: rr(SVC, T.PTR, ttl ? 4500 : 0, encName(this.inst()), false),
      srv: rr(this.inst(), T.SRV, ttl ? 120 : 0, Buffer.concat([srv, encName(this.hostName())]), true),
      txt: rr(this.inst(), T.TXT, ttl ? 4500 : 0, txt, true),
      a: rr(this.hostName(), T.A, ttl ? 120 : 0, Buffer.from(ip.split('.').map(Number)), true),
      meta: rr(META, T.PTR, ttl ? 4500 : 0, encName(SVC), false),
    };
  }
  announce(on) {
    if (!this.me.i || this.port < 0) return;
    return this.out((ip) => {
      const r = this.records(ip, on);
      return msgOf({ resp: true, ans: [r.ptr, r.srv, r.txt, r.a] });
    });
  }
  async setVisible(on, keepChoice) {
    const was = (this.visible || this.jam) && this.me.i;
    if (!keepChoice) this.visible = !!on;
    on = this.visible || !!this.jam;
    if (!on) {
      if (was && this.sock) await this.announce(false);
      return;
    }
    await this.listen();
    if (!(await this.mdns())) return;
    // say hello a few times, like phones do, so everyone on the Wi-Fi hears it
    this.announce(true);
    setTimeout(() => (this.visible || this.jam) && this.announce(true), 1000);
    setTimeout(() => (this.visible || this.jam) && this.announce(true), 3000);
  }
  setProfile(p) {
    const old = this.me.i;
    if (old && old !== p.i && (this.visible || this.jam)) this.announce(false);
    this.me = { i: String(p.i || ''), n: String(p.n || ''), c: String(p.c || '') };
    if (this.visible || this.jam) this.setVisible(this.visible, true);
  }

  onPacket(m, ri) {
    if (!m.resp) return this.answer(m, ri);
    this.lastFrom = clean(ri.address);
    for (const f of this.listeners) {
      try {
        f(m, ri);
      } catch {}
    }
    // responses: remember what other Sonatas said about themselves
    const now = Date.now();
    for (const r of m.rrs) {
      const n = r.name.toLowerCase();
      if (r.type === T.PTR && n === SVC.toLowerCase() && typeof r.data === 'string') {
        if (r.ttl === 0) this.found.delete(r.data.toLowerCase());
        else {
          const k = r.data.toLowerCase();
          const f = this.found.get(k) || { inst: r.data, from: ri.address };
          f.seen = now;
          f.from = ri.address;
          this.found.set(k, f);
        }
      } else if (r.type === T.SRV && r.data) this.cache.srv.set(n, r.data);
      else if (r.type === T.TXT && r.data) this.cache.txt.set(n, r.data);
      else if (r.type === T.A && r.data) this.cache.a.set(n, r.data);
    }
    if (this.looking) this.report();
  }
  answer(m, ri) {
    if (!(this.visible || this.jam) || !this.me.i || this.port < 0) return;
    const inst = this.inst().toLowerCase(), host = this.hostName().toLowerCase();
    const want = new Set();
    let qu = false;
    for (const q of m.qs) {
      const n = q.name.toLowerCase(), any = q.type === T.ANY;
      if (n === SVC.toLowerCase() && (q.type === T.PTR || any)) want.add('ptr');
      else if (n === META.toLowerCase() && (q.type === T.PTR || any)) want.add('meta');
      else if (n === inst && (q.type === T.SRV || any)) want.add('srv');
      else if (n === inst && (q.type === T.TXT || any)) want.add('txt');
      else if (n === host && (q.type === T.A || any)) want.add('a');
      else continue;
      if (q.qu) qu = true;
    }
    if (!want.size) return;
    const legacy = ri.port !== MDNS_PORT;
    const build = (ip) => {
      const r = this.records(ip, true);
      const ans = [], add = [];
      if (want.has('meta')) ans.push(r.meta);
      if (want.has('ptr')) ans.push(r.ptr);
      if (want.has('srv')) ans.push(r.srv);
      if (want.has('txt')) ans.push(r.txt);
      if (want.has('a')) ans.push(r.a);
      if (want.has('ptr') || want.has('srv')) {
        if (!want.has('srv')) add.push(r.srv);
        if (!want.has('txt')) add.push(r.txt);
        if (!want.has('a')) add.push(r.a);
      }
      return msgOf({ id: legacy ? m.id : 0, resp: true, ans, add });
    };
    const src = { address: clean(ri.address), port: ri.port };
    if (legacy || qu) this.out(build, src);
    if (!legacy) this.out((ip) => (addrs().some((a) => a.ip === ip && sameNet(a, src.address)) ? build(ip) : null));
  }
  queryPacket(name) {
    return msgOf({ qs: [[name, T.PTR]] });
  }
  query() {
    return this.out(() => msgOf({ qs: [[SVC, T.PTR]] }));
  }
  async startLooking() {
    if (this.looking) {
      this.report();
      return;
    }
    if (!(await this.mdns())) return;
    this.looking = true;
    let n = 0;
    const tick = () => {
      if (!this.looking) return;
      this.query();
      // forget people we haven't heard from for a while (they left the Wi-Fi or closed Sonata)
      const now = Date.now();
      for (const [k, f] of this.found) if (now - f.seen > 40000) this.found.delete(k);
      this.report();
      this.lookT = setTimeout(tick, n++ < 3 ? 1500 : 8000);
    };
    tick();
  }
  stopLooking() {
    this.looking = false;
    clearTimeout(this.lookT);
    this.found.clear();
  }
  report() {
    const list = [];
    for (const [k, f] of this.found) {
      const txt = this.cache.txt.get(k), srv = this.cache.srv.get(k);
      if (!txt || !srv || !txt.i || txt.i === this.me.i) continue;
      const h = this.cache.a.get(String(srv.target).toLowerCase()) || clean(f.from);
      list.push({ i: txt.i, n: txt.n || '', c: txt.c || '', j: txt.j || '', jn: txt.jn || '', h, port: srv.port });
    }
    const sig = JSON.stringify(list);
    if (sig === this.lastSig) return; // only when someone arrives, leaves or changes
    this.lastSig = sig;
    this.reported = Date.now();
    this.send({ t: 'near', list });
  }

  close() {
    this.stopLooking();
    clearInterval(this.joinT);
    const s = this.sock;
    const done = () => {
      try {
        s && s.close();
      } catch {}
      try {
        this.server && this.server.close();
      } catch {}
    };
    if ((this.visible || this.jam) && s) this.announce(false).then(done, done);
    else done();
  }
}

module.exports = { Net, parse, msgOf, rr, encName, T, onLan };
