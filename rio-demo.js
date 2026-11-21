#!/usr/bin/env node
/*
 * rio wire demo: talks to a running rio server over its WebSocket protocol.
 *
 *   node rio-demo.js [ws://host:port]
 *
 * Phase 1 opens a widget window, clicks "increment", and shows the server
 * sending back the recomputed widget tree.
 *
 * Phase 2 connects two independent sessions, both open the shared chat app,
 * and one session's message is pushed to the other -- that is rio's design:
 * windows are per-session, resources (the Vfs, the chat channel) are shared.
 */
const WebSocket = require('ws');

const base = (process.argv[2] || 'ws://localhost:8099').replace(/\/+$/, '') + '/';

function parseFrame(line) {
  const sp = line.indexOf(' ');
  const cmd = sp < 0 ? line : line.slice(0, sp);
  const kv = {};
  if (sp >= 0) {
    for (const pair of line.slice(sp + 1).split(' ')) {
      const eq = pair.indexOf('=');
      if (eq > 0) kv[pair.slice(0, eq)] = pair.slice(eq + 1);
    }
  }
  return { cmd, kv };
}

function decodeData(data) {
  return Buffer.from(data || '', 'base64').toString('utf8');
}

function pretty(desc) {
  try { return decodeURIComponent(desc); } catch (_) { return desc; }
}

function widgetId(desc, kind, label) {
  for (const line of pretty(desc).split('\n')) {
    if (!line.startsWith(kind + ' id=')) continue;
    if (label == null) return Number(line.match(/ id=(\d+)/)[1]);
    const m = line.match(/ label=([^ ]+)/);
    if (m && decodeURIComponent(m[1]) === label) return Number(line.match(/ id=(\d+)/)[1]);
  }
  return -1;
}

class Session {
  constructor(clientId) {
    this.clientId = clientId;
    this.frames = [];
    this.waiters = [];
    this.ws = new WebSocket(base + '?client=' + encodeURIComponent(clientId));
    this.ready = new Promise((resolve, reject) => {
      const timer = setTimeout(() => reject(new Error('timed out connecting to ' + base)), 5000);
      this.ws.once('open', () => { clearTimeout(timer); resolve(); });
      this.ws.once('error', (e) => { clearTimeout(timer); reject(e); });
    });
    this.ws.on('message', (buf) => {
      const frame = parseFrame(buf.toString());
      this.frames.push(frame);
      for (const w of [...this.waiters]) {
        if (w.pred(frame)) {
          this.waiters.splice(this.waiters.indexOf(w), 1);
          clearTimeout(w.timer);
          w.resolve(frame);
        }
      }
    });
  }

  send(line) { this.ws.send(line); }

  waitFor(pred, ms = 15000) {
    const seen = this.frames.find(pred);
    if (seen) return Promise.resolve(seen);
    return new Promise((resolve, reject) => {
      const waiter = { pred, resolve, timer: null };
      waiter.timer = setTimeout(() => {
        this.waiters.splice(this.waiters.indexOf(waiter), 1);
        reject(new Error('timed out waiting for a server frame'));
      }, ms);
      this.waiters.push(waiter);
    });
  }

  async openApp(app) {
    this.send('OPEN app=' + app + ' x=80 y=60 w=520 h=420');
    const win = await this.waitFor((f) =>
      f.cmd === 'WIN' && decodeURIComponent(f.kv.title || '') === app);
    const id = Number(win.kv.id);
    const widgets = await this.waitFor((f) => f.cmd === 'WIDGETS' && f.kv.id === String(id));
    return { id, widgets: decodeData(widgets.kv.data) };
  }

  close() { try { this.ws.close(); } catch (_) {} }
}

async function main() {
  console.log('rio demo ->', base);

  const a = new Session('rio-demo-a-' + process.pid);
  const b = new Session('rio-demo-b-' + process.pid);
  await Promise.all([a.ready, b.ready]);

  console.log('\n[1] one session, one widget window');
  const w = await a.openApp('widgets');
  const inc = widgetId(w.widgets, 'button', 'increment');
  console.log('    server sent WIDGETS for window', w.id, '(increment button id=' + inc + ')');
  const before = pretty(w.widgets).match(/count: (\d+)/);
  console.log('    status before:', before ? before[0] : '(missing)');
  a.send('ACTION id=' + w.id + ' widget=' + inc + ' op=click');
  const changed = await a.waitFor((f) =>
    f.cmd === 'WIDGETS' && f.kv.id === String(w.id) && /count: 1/.test(pretty(decodeData(f.kv.data))));
  console.log('    clicked increment -> server pushed:', pretty(decodeData(changed.kv.data)).match(/count: 1/)[0]);

  console.log('\n[2] two sessions, shared chat channel');
  const ca = await a.openApp('chat');
  const cb = await b.openApp('chat');
  const field = widgetId(ca.widgets, 'textfield');
  const send = widgetId(ca.widgets, 'button', 'Send');
  const message = 'hello from session A';
  a.send('ACTION id=' + ca.id + ' widget=' + field + ' op=change value=' + encodeURIComponent(message));
  a.send('ACTION id=' + ca.id + ' widget=' + send + ' op=click');
  await a.waitFor((f) =>
    f.cmd === 'WIDGETS' && f.kv.id === String(ca.id) && pretty(decodeData(f.kv.data)).includes(message));
  await b.waitFor((f) =>
    f.cmd === 'WIDGETS' && f.kv.id === String(cb.id) && pretty(decodeData(f.kv.data)).includes(message));
  console.log('    session A sent:', message);
  console.log('    session B received it in its own chat window (id=' + cb.id + ')');

  a.close();
  b.close();
  console.log('\nOK: windows and state are server-owned; input goes out as ACTION/KEY/MOUSE, state comes back as WIN/SURFACE/WIDGETS.');
}

main().catch((e) => {
  console.error('demo failed:', e.message);
  console.error('is rio running? start it with: ./out/rio-server -- 8099 rio-browser .');
  process.exit(1);
});
