#!/usr/bin/env node
// CamDeck bridge — controls OBSBOT Tail 2 (and other VISCA/OSC PTZ cameras)
// from one touch screen. No npm packages needed: just Node 18+ (and ffmpeg for live previews).
//
//   node server.js            -> open http://<this-computer-ip>:8080 on your iPad / phone / laptop
//
'use strict';
const http = require('http');
const dgram = require('dgram');
const net = require('net');
const fs = require('fs');
const path = require('path');
const { spawn } = require('child_process');
const os = require('os');

const CONFIG_PATH = process.env.CAMDECK_CONFIG || path.join(__dirname, 'config.json');
let config = JSON.parse(fs.readFileSync(CONFIG_PATH, 'utf8'));
const PUBLIC = path.join(__dirname, 'public');
const log = (...a) => console.log(new Date().toISOString().slice(11, 19), ...a);

// ---------------------------------------------------------------- state
const state = {
  activeId: config.cameras[0] && config.cameras[0].id,
  cams: {}
};
for (const c of config.cameras) {
  state.cams[c.id] = { online: false, tracking: false, lock: false, aiMode: 1, zoom: 0, lastSeen: 0 };
}
const camById = id => (id === 'active' ? config.cameras.find(c => c.id === state.activeId) : config.cameras.find(c => c.id === id));

// ---------------------------------------------------------------- SSE (keeps every tablet + Stream Deck in sync)
const sseClients = new Set();
function broadcast(type = 'state', extra = {}) {
  const msg = `event: ${type}\ndata: ${JSON.stringify({ ...state, ...extra })}\n\n`;
  for (const res of sseClients) res.write(msg);
}

// ---------------------------------------------------------------- VISCA
const hex = s => Buffer.from(s.replace(/[^0-9a-f]/gi, ''), 'hex');
const nib4 = v => { v = v & 0xffff; return [(v >> 12) & 15, (v >> 8) & 15, (v >> 4) & 15, v & 15]; };
const clamp = (v, a, b) => Math.max(a, Math.min(b, v));

class Visca {
  constructor(cam) {
    this.cam = cam;
    this.seq = 1;
    this.pending = null;
    const v = cam.visca || {};
    this.port = v.port || 52381;
    this.framing = v.framing || 'sony';     // 'sony' = VISCA-over-IP header, 'raw' = bare VISCA bytes
    this.transport = v.transport || 'udp';
    if (this.transport === 'udp') {
      this.sock = dgram.createSocket('udp4');
      this.sock.on('message', m => this.onReply(m));
      this.sock.on('error', e => log(cam.name, 'visca udp error', e.message));
      this.sock.bind();
    }
  }
  frame(payload, type = 0x0100) {
    if (this.framing !== 'sony') return payload;
    const h = Buffer.alloc(8);
    h.writeUInt16BE(type, 0);
    h.writeUInt16BE(payload.length, 2);
    h.writeUInt32BE(this.seq++ >>> 0, 4);
    return Buffer.concat([h, payload]);
  }
  send(bytes, type) {
    const pkt = this.frame(Buffer.isBuffer(bytes) ? bytes : Buffer.from(bytes), type);
    if (this.transport === 'udp') {
      this.sock.send(pkt, this.port, this.cam.ip);
    } else {
      if (!this.tcp || this.tcp.destroyed) {
        this.tcp = net.connect(this.port, this.cam.ip);
        this.tcp.on('data', m => this.onReply(m));
        this.tcp.on('error', e => log(this.cam.name, 'visca tcp error', e.message));
      }
      this.tcp.write(pkt);
    }
  }
  onReply(m) {
    const i = m.indexOf(0x90);
    if (i < 0) return;
    const p = m.subarray(i);
    state.cams[this.cam.id].lastSeen = Date.now();
    if (p[1] === 0x50 && this.pending) { const r = this.pending; this.pending = null; r(p); }
  }
  inquire(bytes, timeout = 400) {
    return new Promise(resolve => {
      if (this.pending) this.pending(null);
      this.pending = resolve;
      setTimeout(() => { if (this.pending === resolve) { this.pending = null; resolve(null); } }, timeout);
      this.send(bytes, 0x0110);
    });
  }
  // ---- commands
  drive(pan, tilt) { // pan/tilt in -1..1
    const curve = v => Math.sign(v) * Math.pow(Math.abs(v), 1.25);
    const ps = clamp(Math.round(Math.abs(curve(pan)) * 0x18), 1, 0x18);
    const ts = clamp(Math.round(Math.abs(curve(tilt)) * 0x14), 1, 0x14);
    const dead = 0.06;
    const x = Math.abs(pan) < dead ? 3 : (pan < 0 ? 1 : 2);
    const y = Math.abs(tilt) < dead ? 3 : (tilt > 0 ? 1 : 2);
    this.send([0x81, 0x01, 0x06, 0x01, ps, ts, x, y, 0xff]);
  }
  stop() { this.send([0x81, 0x01, 0x06, 0x01, 0x01, 0x01, 0x03, 0x03, 0xff]); }
  zoomDrive(dir) { // -1..1
    if (Math.abs(dir) < 0.05) return this.send([0x81, 0x01, 0x04, 0x07, 0x00, 0xff]);
    const p = clamp(Math.round(Math.abs(dir) * 7), 0, 7);
    this.send([0x81, 0x01, 0x04, 0x07, (dir > 0 ? 0x20 : 0x30) | p, 0xff]);
  }
  zoomTo(z) { // 0..1
    const v = Math.round(clamp(z, 0, 1) * (this.cam.zoomMax || 16384));
    this.send([0x81, 0x01, 0x04, 0x47, ...nib4(v), 0xff]);
  }
  relMove(panUnits, tiltUnits, speed = 0x14) {
    this.send([0x81, 0x01, 0x06, 0x03, clamp(speed, 1, 0x18), clamp(speed, 1, 0x14), ...nib4(Math.round(panUnits)), ...nib4(Math.round(tiltUnits)), 0xff]);
  }
  home() { this.send([0x81, 0x01, 0x06, 0x04, 0xff]); }
  presetRecall(n) { this.send([0x81, 0x01, 0x04, 0x3f, 0x02, n & 0x7f, 0xff]); }
  presetSave(n) { this.send([0x81, 0x01, 0x04, 0x3f, 0x01, n & 0x7f, 0xff]); }
  autoFocus() { this.send([0x81, 0x01, 0x04, 0x38, 0x02, 0xff]); }
  async zoomPos() {
    const r = await this.inquire([0x81, 0x09, 0x04, 0x47, 0xff]);
    if (!r || r.length < 7) return null;
    const v = (r[2] << 12) | (r[3] << 8) | (r[4] << 4) | r[5];
    return clamp(v / (this.cam.zoomMax || 16384), 0, 1);
  }
}

// ---------------------------------------------------------------- OSC
function oscPad(b) { const n = 4 - (b.length % 4); return Buffer.concat([b, Buffer.alloc(n)]); }
function oscMessage(address, args) {
  let tags = ',';
  const parts = [];
  for (const a of args) {
    if (typeof a === 'string') { tags += 's'; parts.push(oscPad(Buffer.from(a))); }
    else if (Number.isInteger(a)) { tags += 'i'; const b = Buffer.alloc(4); b.writeInt32BE(a); parts.push(b); }
    else { tags += 'f'; const b = Buffer.alloc(4); b.writeFloatBE(a); parts.push(b); }
  }
  return Buffer.concat([oscPad(Buffer.from(address)), oscPad(Buffer.from(tags)), ...parts]);
}
const oscSock = dgram.createSocket('udp4');
oscSock.bind();
function osc(cam, key, vars = {}) {
  const cmd = config.osc.commands[key];
  if (!cmd) return false;
  const args = cmd.args.map(a => (typeof a === 'string' && a.startsWith('$') ? vars[a.slice(1)] : a)).filter(a => a !== undefined);
  oscSock.send(oscMessage(cmd.address, args), cam.oscPort || 9000, cam.ip);
  return true;
}

// ---------------------------------------------------------------- camera actions
const visca = {};
for (const c of config.cameras) visca[c.id] = new Visca(c);
const lastPtz = {};

function frameMath(cam, box, zoom) {
  const maxMag = cam.maxMagnification || 5;
  const wide = (cam.wideHFov || 85) * Math.PI / 180;
  const mag = 1 + (maxMag - 1) * zoom;
  const tH = Math.tan(wide / 2) / mag;            // tan(hfov/2) at current zoom
  const tV = tH * 9 / 16;
  const cx = box.x + box.w / 2, cy = box.y + box.h / 2;
  const panDeg = Math.atan((cx - 0.5) * 2 * tH) * 180 / Math.PI;
  const tiltDeg = -Math.atan((cy - 0.5) * 2 * tV) * 180 / Math.PI;
  const fill = (config.box && config.box.fill) || 0.55;
  const frac = Math.max(box.w, box.h, 0.02);
  const newMag = clamp(mag * fill / frac, 1, maxMag);
  return { panDeg, tiltDeg, newZoom: (newMag - 1) / (maxMag - 1), mag };
}

async function act(cam, action, p) {
  const v = visca[cam.id];
  const s = state.cams[cam.id];
  const useOscPtz = cam.ptzProtocol === 'osc';
  const inv = (val, flag) => (flag ? -val : val);
  switch (action) {
    case 'ptz': {
      const pan = inv(clamp(+p.pan || 0, -1, 1), cam.invertPan), tilt = inv(clamp(+p.tilt || 0, -1, 1), cam.invertTilt);
      lastPtz[cam.id] = Date.now();
      if (useOscPtz) {
        if (Math.abs(pan) > 0.06) osc(cam, pan < 0 ? 'panLeft' : 'panRight', { speed100: Math.round(Math.abs(pan) * 100) });
        if (Math.abs(tilt) > 0.06) osc(cam, tilt > 0 ? 'tiltUp' : 'tiltDown', { speed100: Math.round(Math.abs(tilt) * 100) });
      } else v.drive(pan, tilt);
      if (s.tracking && (Math.abs(pan) > 0.06 || Math.abs(tilt) > 0.06)) { /* manual move overrides AI */ }
      return;
    }
    case 'stop':
      lastPtz[cam.id] = 0;
      if (useOscPtz) { osc(cam, 'panLeft', { speed100: 0 }); osc(cam, 'tiltUp', { speed100: 0 }); } else v.stop();
      return;
    case 'zoom': return v.zoomDrive(clamp(+p.dir || 0, -1, 1));
    case 'zoomTo': {
      const z = clamp(+p.v || 0, 0, 1); s.zoom = z;
      if (useOscPtz) osc(cam, 'zoomTo', { zoom100: Math.round(z * 100) }); else v.zoomTo(z);
      return broadcast();
    }
    case 'home': if (useOscPtz) osc(cam, 'home'); else v.home(); return;
    case 'focus': return v.autoFocus();
    case 'recall': return v.presetRecall(+p.n || 0);
    case 'save': return v.presetSave(+p.n || 0);
    case 'track': {
      const on = p.on === undefined ? !s.tracking : (p.on === true || p.on === 'true' || p.on === '1' || p.on === 1);
      osc(cam, on ? 'trackOn' : 'trackOff'); s.tracking = on; if (!on) s.lock = false;
      return broadcast();
    }
    case 'lock': {
      const on = p.on === undefined ? !s.lock : (p.on === true || p.on === 'true' || p.on === '1' || p.on === 1);
      if (on && !s.tracking) { osc(cam, 'trackOn'); s.tracking = true; }
      osc(cam, on ? 'lockOn' : 'lockOff'); s.lock = on;
      return broadcast();
    }
    case 'aimode': osc(cam, 'aiMode', { mode: +p.mode || 0 }); s.aiMode = +p.mode || 0; return broadcast();
    case 'box': {
      // Draw-a-box: either hand the rectangle straight to the camera (if a select-target command is configured)
      // or frame it ourselves (pan/tilt/zoom so the box is centred), then switch AI tracking + lock on.
      const box = { x: clamp(+p.x, 0, 1), y: clamp(+p.y, 0, 1), w: clamp(+p.w, 0, 1), h: clamp(+p.h, 0, 1) };
      if (config.osc.commands.selectTargetRect) {
        osc(cam, 'trackOn'); s.tracking = true;
        osc(cam, 'selectTargetRect', box); s.lock = true; broadcast();
        return { mode: 'native' };
      }
      const zoomNow = (await v.zoomPos()) ?? s.zoom;
      const m = frameMath(cam, box, zoomNow);
      const doZoom = p.zoom !== false && p.zoom !== 'false';
      if (s.tracking) { osc(cam, 'trackOff'); }
      v.relMove(inv(m.panDeg * (cam.panUnitsPerDegree || 14.4), cam.invertPan), inv(m.tiltDeg * (cam.tiltUnitsPerDegree || 14.4), cam.invertTilt));
      if (doZoom) { setTimeout(() => v.zoomTo(m.newZoom), 120); s.zoom = m.newZoom; }
      const track = p.track !== false && p.track !== 'false';
      if (track) {
        setTimeout(() => {
          osc(cam, 'trackOn'); s.tracking = true;
          if (config.box.lockAfterFrame !== false) { setTimeout(() => { osc(cam, 'lockOn'); s.lock = true; broadcast(); }, 250); }
          broadcast();
        }, (config.box && config.box.settleMs) || 900);
      }
      broadcast();
      return { mode: 'frame', ...m, zoomFrom: zoomNow };
    }
    case 'nudge': // relative move in raw VISCA units (used by calibration)
      return v.relMove(+p.pan || 0, +p.tilt || 0, 0x10);
    case 'calibrate': {
      if (p.panUnitsPerDegree) cam.panUnitsPerDegree = +p.panUnitsPerDegree;
      if (p.tiltUnitsPerDegree) cam.tiltUnitsPerDegree = +p.tiltUnitsPerDegree;
      fs.writeFileSync(CONFIG_PATH, JSON.stringify(config, null, 2));
      log(cam.name, 'calibrated', cam.panUnitsPerDegree, cam.tiltUnitsPerDegree);
      return { panUnitsPerDegree: cam.panUnitsPerDegree, tiltUnitsPerDegree: cam.tiltUnitsPerDegree };
    }
    case 'visca': return v.send(hex(String(p.hex || '')));
    case 'osc': {
      const args = Array.isArray(p.args) ? p.args : String(p.args || '').split(',').filter(Boolean).map(a => (isNaN(a) ? a : +a));
      oscSock.send(oscMessage(String(p.address), args), cam.oscPort || 9000, cam.ip); return;
    }
    default: throw new Error('unknown action ' + action);
  }
}

// Safety: if a joystick client disappears mid-move, stop the camera.
setInterval(() => {
  for (const id in lastPtz) if (lastPtz[id] && Date.now() - lastPtz[id] > 600) { lastPtz[id] = 0; act(camById(id), 'stop', {}); }
}, 200);

// Poll zoom + reachability every 3 s
setInterval(async () => {
  let changed = false;
  for (const c of config.cameras) {
    const z = await visca[c.id].zoomPos();
    const s = state.cams[c.id];
    const online = z !== null || Date.now() - s.lastSeen < 8000;
    if (z !== null && Math.abs(z - s.zoom) > 0.005) { s.zoom = z; changed = true; }
    if (online !== s.online) { s.online = online; changed = true; }
  }
  if (changed) broadcast();
}, 3000);

// ---------------------------------------------------------------- live preview (RTSP -> MJPEG via ffmpeg)
const previews = {};
function preview(cam, req, res) {
  if (!cam.rtsp) { res.writeHead(404); return res.end('no rtsp url'); }
  let p = previews[cam.id];
  if (!p) {
    const w = cam.previewWidth || 960;
    const args = ['-loglevel', 'error', '-rtsp_transport', 'tcp', '-fflags', 'nobuffer', '-flags', 'low_delay',
      '-i', cam.rtsp, '-an', '-vf', `fps=15,scale=${w}:-2`, '-q:v', '7', '-f', 'image2pipe', '-vcodec', 'mjpeg', '-'];
    const ff = spawn(process.env.FFMPEG || 'ffmpeg', args);
    p = previews[cam.id] = { ff, clients: new Set(), buf: Buffer.alloc(0), last: null };
    ff.stderr.on('data', d => log(cam.name, 'ffmpeg', String(d).trim()));
    ff.on('error', e => log('ffmpeg not found / failed:', e.message));
    ff.on('exit', () => { for (const r of p.clients) r.end(); delete previews[cam.id]; });
    ff.stdout.on('data', d => {
      p.buf = Buffer.concat([p.buf, d]);
      for (;;) {
        const s = p.buf.indexOf(Buffer.from([0xff, 0xd8]));
        const e = p.buf.indexOf(Buffer.from([0xff, 0xd9]), s + 2);
        if (s < 0 || e < 0) break;
        const jpg = p.buf.subarray(s, e + 2);
        p.buf = p.buf.subarray(e + 2);
        p.last = jpg;
        for (const r of p.clients) r.write(`--frame\r\nContent-Type: image/jpeg\r\nContent-Length: ${jpg.length}\r\n\r\n`), r.write(jpg), r.write('\r\n');
      }
      if (p.buf.length > 5e6) p.buf = Buffer.alloc(0);
    });
  }
  clearTimeout(p.killTimer);
  res.writeHead(200, { 'Content-Type': 'multipart/x-mixed-replace; boundary=frame', 'Cache-Control': 'no-store', Connection: 'close' });
  p.clients.add(res);
  req.on('close', () => {
    p.clients.delete(res);
    if (!p.clients.size) p.killTimer = setTimeout(() => p.ff.kill('SIGKILL'), 5000);
  });
}

// ---------------------------------------------------------------- HTTP
function body(req) {
  return new Promise(r => { let d = ''; req.on('data', c => (d += c)); req.on('end', () => { try { r(d ? JSON.parse(d) : {}); } catch { r({}); } }); });
}
const types = { '.html': 'text/html; charset=utf-8', '.js': 'text/javascript', '.css': 'text/css', '.json': 'application/json', '.png': 'image/png', '.svg': 'image/svg+xml', '.webmanifest': 'application/manifest+json' };

const server = http.createServer(async (req, res) => {
  const url = new URL(req.url, 'http://x');
  const parts = url.pathname.split('/').filter(Boolean);
  res.setHeader('Access-Control-Allow-Origin', '*');
  if (req.method === 'OPTIONS') { res.setHeader('Access-Control-Allow-Headers', 'content-type'); res.writeHead(204); return res.end(); }
  const json = (o, code = 200) => { res.writeHead(code, { 'Content-Type': 'application/json' }); res.end(JSON.stringify(o ?? { ok: true })); };
  try {
    if (parts[0] === 'api') {
      const q = Object.fromEntries(url.searchParams);
      const p = req.method === 'POST' ? { ...q, ...(await body(req)) } : q;
      // /api/state
      if (parts[1] === 'state') return json({ ...state, cameras: config.cameras.map(({ id, name, color, rtsp, ptzProtocol }) => ({ id, name, color, preview: !!rtsp, ptzProtocol })), aiModes: config.osc.aiModes, nativeBox: !!config.osc.commands.selectTargetRect });
      // /api/events (server-sent events)
      if (parts[1] === 'events') {
        res.writeHead(200, { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-cache', Connection: 'keep-alive' });
        res.write(`event: state\ndata: ${JSON.stringify(state)}\n\n`);
        sseClients.add(res); req.on('close', () => sseClients.delete(res));
        return;
      }
      // /api/select/:id   /api/next   /api/prev   (Stream Deck friendly)
      if (parts[1] === 'select' || parts[1] === 'next' || parts[1] === 'prev') {
        const ids = config.cameras.map(c => c.id);
        let i = ids.indexOf(state.activeId);
        if (parts[1] === 'select') { const t = parts[2] || p.id; i = ids.includes(t) ? ids.indexOf(t) : clamp((+t || 1) - 1, 0, ids.length - 1); }
        else i = (i + (parts[1] === 'next' ? 1 : ids.length - 1)) % ids.length;
        state.activeId = ids[i]; broadcast();
        return json({ activeId: state.activeId });
      }
      // /api/cam/:id/preview(.mjpg)   /api/cam/:id/:action
      if (parts[1] === 'cam') {
        const cam = camById(parts[2]) || config.cameras[(+parts[2] || 0) - 1];
        if (!cam) return json({ error: 'no such camera' }, 404);
        if (parts[3] && parts[3].startsWith('preview') || parts[3] === 'thumb') return preview(cam, req, res);
        const r = await act(cam, parts[3], p);
        return json(r || { ok: true });
      }
      return json({ error: 'not found' }, 404);
    }
    // static
    let f = path.join(PUBLIC, url.pathname === '/' ? 'index.html' : path.normalize(url.pathname));
    if (!f.startsWith(PUBLIC) || !fs.existsSync(f)) { res.writeHead(404); return res.end('not found'); }
    res.writeHead(200, { 'Content-Type': types[path.extname(f)] || 'application/octet-stream' });
    fs.createReadStream(f).pipe(res);
  } catch (e) {
    log('error', e.message);
    json({ error: e.message }, 400);
  }
});

server.listen(config.port || 8080, () => {
  const ips = Object.values(os.networkInterfaces()).flat().filter(i => i && i.family === 'IPv4' && !i.internal).map(i => i.address);
  log(`CamDeck running. Open on your tablet/phone:`);
  for (const ip of ips) log(`   http://${ip}:${config.port || 8080}`);
  log(`Cameras: ${config.cameras.map(c => `${c.name} (${c.ip})`).join(', ')}`);
});
