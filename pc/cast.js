// Sonata for PC: Play on TV (Google Cast), written by hand.
// The phone app uses Google's Cast library; on Windows there isn't one, so this file speaks the Cast
// language itself: it finds Chromecasts and Google TVs on the Wi-Fi (mDNS, "_googlecast._tcp"), opens
// the TV's secure connection on port 8009, starts Sonata's TV page (receiver A7025AD3, the same one the
// phone uses: tv/index.html) and tells it which song to play. The TV fetches the song from this PC's
// little web server (/cast/file/<secret>/<number>, see net.js).
const tls = require('tls');
const crypto = require('crypto');

const APP_ID = 'A7025AD3';
const NS = {
  conn: 'urn:x-cast:com.google.cast.tp.connection',
  beat: 'urn:x-cast:com.google.cast.tp.heartbeat',
  recv: 'urn:x-cast:com.google.cast.receiver',
  media: 'urn:x-cast:com.google.cast.media',
  sonata: 'urn:x-cast:io.github.shrowdkamzshipit.sonata',
};
const GC = '_googlecast._tcp.local';

/* ---------- the Cast message (a tiny protobuf, by hand) ---------- */
function varint(n) {
  const out = [];
  while (n > 127) {
    out.push((n & 127) | 128);
    n = Math.floor(n / 128);
  }
  out.push(n);
  return Buffer.from(out);
}
function field(tag, buf) {
  return Buffer.concat([Buffer.from([tag]), varint(buf.length), buf]);
}
function encode(src, dst, ns, data) {
  const body = Buffer.concat([
    Buffer.from([0x08, 0x00]), // protocol version 0
    field(0x12, Buffer.from(src)),
    field(0x1a, Buffer.from(dst)),
    field(0x22, Buffer.from(ns)),
    Buffer.from([0x28, 0x00]), // payload is text
    field(0x32, Buffer.from(typeof data === 'string' ? data : JSON.stringify(data))),
  ]);
  const len = Buffer.alloc(4);
  len.writeUInt32BE(body.length, 0);
  return Buffer.concat([len, body]);
}
function decode(buf) {
  const m = {};
  let i = 0;
  const rv = () => {
    let n = 0, mul = 1, b;
    do {
      b = buf[i++];
      n += (b & 127) * mul;
      mul *= 128;
    } while (b & 128 && i < buf.length);
    return n;
  };
  while (i < buf.length) {
    const key = rv(), f = key >> 3, wt = key & 7;
    if (wt === 0) {
      const v = rv();
      if (f === 5) m.type = v;
    } else if (wt === 2) {
      const len = rv(), s = buf.subarray(i, i + len);
      i += len;
      if (f === 2) m.src = s.toString();
      else if (f === 3) m.dst = s.toString();
      else if (f === 4) m.ns = s.toString();
      else if (f === 6) m.data = s.toString();
    } else break;
  }
  return m;
}

class Cast {
  constructor({ net, emit }) {
    this.net = net; // the Wi-Fi part (net.js): mDNS, the web server, song numbers
    this.emit = emit; // (event) => to the page
    this.devs = new Map(); // instance -> { id, n, d, host, port, seen }
    this.sock = null;
    this.reqId = 1;
    this.waits = new Map();
    this.sender = 'sender-sonata-' + crypto.randomBytes(3).toString('hex');
    net.listeners.add((m, ri) => this.onMdns(m, ri));
  }

  /* ---------- finding TVs ---------- */
  async scan() {
    if (!(await this.net.mdns())) return;
    clearTimeout(this.scanT);
    let n = 0;
    const go = () => {
      this.net.out(() => this.net.queryPacket(GC));
      const now = Date.now();
      for (const [k, d] of this.devs) if (now - d.seen > 60000) this.devs.delete(k);
      this.report();
      if (++n < 8) this.scanT = setTimeout(go, n < 3 ? 1200 : 4000);
    };
    go();
  }
  onMdns(m) {
    let changed = false;
    const ptrs = m.rrs.filter((r) => r.type === 12 && r.name.toLowerCase() === GC.toLowerCase() && typeof r.data === 'string');
    const all = new Map(m.rrs.map((r) => [r.name.toLowerCase() + '/' + r.type, r]));
    for (const p of ptrs) {
      const inst = p.data.toLowerCase();
      const txt = all.get(inst + '/16'), srv = all.get(inst + '/33');
      const d = this.devs.get(inst) || { inst: p.data };
      if (txt && txt.data) {
        d.n = txt.data.fn || d.n || 'TV';
        d.d = txt.data.md || d.d || 'Chromecast';
        d.id = txt.data.id || d.id || inst;
      }
      if (srv && srv.data) {
        d.port = srv.data.port;
        const a = all.get(String(srv.data.target).toLowerCase() + '/1');
        if (a) d.host = a.data;
      }
      d.seen = Date.now();
      if (p.ttl === 0) this.devs.delete(inst);
      else if (d.id && d.port) {
        if (!d.host) d.host = String(this.net.lastFrom || '');
        this.devs.set(inst, d);
      }
      changed = true;
    }
    if (changed) this.report();
  }
  report() {
    const list = [...this.devs.values()].filter((d) => d.host && d.port).map((d) => ({ id: d.id, n: d.n, d: d.d }));
    const sig = JSON.stringify(list);
    if (sig === this.lastSig) return;
    this.lastSig = sig;
    this.emit({ t: 'castdevs', list });
  }

  /* ---------- the connection to the TV ---------- */
  send(dst, ns, data) {
    try {
      if (this.sock && !this.sock.destroyed) this.sock.write(encode(this.sender, dst, ns, data));
    } catch {}
  }
  ask(dst, ns, data, ms = 8000) {
    const id = this.reqId++;
    return new Promise((ok) => {
      const t = setTimeout(() => {
        this.waits.delete(id);
        ok(null);
      }, ms);
      this.waits.set(id, (r) => {
        clearTimeout(t);
        this.waits.delete(id);
        ok(r);
      });
      this.send(dst, ns, { ...data, requestId: id });
    });
  }
  state(st, extra = {}) {
    this.emit({ t: 'cast', st, n: this.name || '', vol: this.vol == null ? 0.5 : this.vol, ...extra });
  }
  async select(id, senderName) {
    const d = [...this.devs.values()].find((x) => x.id === id);
    if (!d) return this.state('fail');
    this.stop(true);
    this.name = d.n;
    this.senderName = senderName || 'Sonata';
    this.state('connecting');
    const ok = await new Promise((done) => {
      const s = tls.connect({ host: d.host, port: d.port, rejectUnauthorized: false, timeout: 10000 }, () => done(true));
      this.sock = s;
      s.once('error', () => done(false));
      s.once('timeout', () => {
        s.destroy();
        done(false);
      });
      let buf = Buffer.alloc(0);
      s.on('data', (c) => {
        buf = Buffer.concat([buf, c]);
        while (buf.length >= 4) {
          const len = buf.readUInt32BE(0);
          if (buf.length < 4 + len) break;
          const m = decode(buf.subarray(4, 4 + len));
          buf = buf.subarray(4 + len);
          this.onMsg(m);
        }
      });
      s.on('close', () => {
        if (this.sock === s) this.lost();
      });
    });
    if (!ok) {
      this.sock = null;
      return this.state('fail');
    }
    this.sock.setTimeout(0);
    this.send('receiver-0', NS.conn, { type: 'CONNECT' });
    this.beatT = setInterval(() => this.send('receiver-0', NS.beat, { type: 'PING' }), 5000);
    // start Sonata's TV page (or use it if it's already open)
    let st = await this.ask('receiver-0', NS.recv, { type: 'GET_STATUS' }, 5000);
    let app = st && st.status && (st.status.applications || []).find((a) => a.appId === APP_ID);
    if (!app) {
      st = await this.ask('receiver-0', NS.recv, { type: 'LAUNCH', appId: APP_ID }, 20000);
      app = st && st.status && (st.status.applications || []).find((a) => a.appId === APP_ID);
      for (let k = 0; k < 10 && !app && this.sock; k++) {
        await new Promise((r) => setTimeout(r, 1000));
        st = await this.ask('receiver-0', NS.recv, { type: 'GET_STATUS' }, 4000);
        app = st && st.status && (st.status.applications || []).find((a) => a.appId === APP_ID);
      }
    }
    if (!app || !this.sock) {
      this.stop(true);
      return this.state('fail', { n: d.n });
    }
    this.tid = app.transportId;
    this.sid = app.sessionId;
    if (st.status.volume) this.vol = st.status.volume.level;
    this.send(this.tid, NS.conn, { type: 'CONNECT', origin: {}, userAgent: 'Sonata for PC', senderInfo: { sdkType: 2, version: '1.0', platform: 4, connectionType: 1 } });
    await this.net.listen(); // the TV fetches songs from this PC's little web server
    this.net.castTok = crypto.randomBytes(12).toString('hex');
    this.on = true;
    this.mediaSid = null;
    this.state('on');
    this.statusT = setInterval(() => {
      if (this.tid && this.mediaSid) this.send(this.tid, NS.media, { type: 'GET_STATUS', requestId: this.reqId++, mediaSessionId: this.mediaSid });
    }, 2000); // every 2 seconds: enough to keep the PC's lyrics and progress bar close to the TV, and lighter for the TV
  }
  onMsg(m) {
    let o = null;
    try {
      o = JSON.parse(m.data);
    } catch {
      return;
    }
    if (m.ns === NS.beat && o.type === 'PING') return this.send(m.src, NS.beat, { type: 'PONG' });
    if (o.requestId && this.waits.has(o.requestId)) this.waits.get(o.requestId)(o);
    if (m.ns === NS.recv && o.type === 'RECEIVER_STATUS' && o.status) {
      if (o.status.volume && typeof o.status.volume.level === 'number') {
        const v = o.status.volume.level;
        if (this.on && Math.abs(v - (this.vol || 0)) > 0.005) {
          this.vol = v;
          this.state('on');
        }
        this.vol = v;
      }
      // someone closed Sonata on the TV (or started another app)
      if (this.on && this.sid && !(o.status.applications || []).some((a) => a.sessionId === this.sid)) this.lost();
    } else if (m.ns === NS.media && o.type === 'MEDIA_STATUS') {
      const s = (o.status || [])[0];
      if (s) {
        this.mediaSid = s.mediaSessionId;
        this.emit({ t: 'castmedia', ps: s.playerState, pos: Math.round((s.currentTime || 0) * 1000), idle: s.idleReason || '', at: Date.now() });
      }
    } else if (m.ns === NS.media && (o.type === 'LOAD_FAILED' || o.type === 'INVALID_REQUEST')) {
      this.emit({ t: 'cast', st: 'songfail', n: this.loadedTitle || '' });
    } else if (m.ns === NS.sonata && o.t === 'tvinfo') {
      this.emit({ ...o, t: 'castinfo' });
    } else if (m.ns === NS.conn && o.type === 'CLOSE' && m.src === this.tid) this.lost();
  }
  lost() {
    const was = this.on;
    this.stop(true);
    if (was) this.state('off');
  }
  stop(quiet) {
    clearInterval(this.beatT);
    clearInterval(this.statusT);
    if (this.sock && !quiet && this.sid) this.send('receiver-0', NS.recv, { type: 'STOP', sessionId: this.sid, requestId: this.reqId++ });
    const s = this.sock;
    this.sock = null;
    if (s) setTimeout(() => s.destroy(), quiet ? 0 : 400);
    const was = this.on;
    this.on = false;
    this.tid = this.sid = this.mediaSid = null;
    this.net.castTok = null;
    if (was && !quiet) this.state('off');
  }

  /* ---------- what the TV plays ---------- */
  load(o) {
    if (!this.on || !this.tid) return;
    const id = this.net.share(o.fp, o.art || null);
    const host = this.net.host(), port = this.net.port;
    if (!id || !host || port <= 0) return this.state('nowifi');
    const base = `http://${host}:${port}/cast/`;
    this.loadedTitle = o.title || '';
    this.mediaSid = null;
    this.send(this.tid, NS.media, {
      type: 'LOAD',
      requestId: this.reqId++,
      sessionId: this.sid,
      autoplay: !!o.autoplay,
      currentTime: Math.max(0, (o.pos || 0) / 1000),
      media: {
        contentId: base + 'file/' + this.net.castTok + '/' + id,
        contentUrl: base + 'file/' + this.net.castTok + '/' + id,
        streamType: 'BUFFERED',
        contentType: this.net.typeOf ? this.net.typeOf(o.fp) : 'audio/mpeg',
        metadata: { metadataType: 3, title: o.title || '', artist: o.artist || '', albumName: o.album || '', images: [{ url: base + 'art/' + this.net.castTok + '/' + id }] },
        customData: { phone: this.senderName, ...(o.colors ? { colors: o.colors } : {}), ...(o.next ? { next: o.next } : {}) },
      },
    });
  }
  cmd(type, pos) {
    if (!this.on || !this.tid || !this.mediaSid) return;
    const m = { type, requestId: this.reqId++, mediaSessionId: this.mediaSid };
    if (type === 'SEEK') m.currentTime = Math.max(0, (pos || 0) / 1000);
    this.send(this.tid, NS.media, m);
  }
  volume(v) {
    if (!this.on) return;
    this.vol = Math.max(0, Math.min(1, +v || 0));
    this.send('receiver-0', NS.recv, { type: 'SET_VOLUME', volume: { level: this.vol }, requestId: this.reqId++ });
  }
  custom(o) {
    if (this.on && this.tid) this.send(this.tid, NS.sonata, o);
  }
}

module.exports = { Cast, encode, decode, NS, APP_ID };
