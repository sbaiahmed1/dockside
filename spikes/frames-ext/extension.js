// Spike A: can a VS Code webview (panel and view) read device frames from a local WebSocket, and how does
// that compare with relaying the same frames through webview.postMessage?
const vscode = require('vscode');
const http = require('http');
const crypto = require('crypto');
const { WebSocketServer, WebSocket } = require('ws');
const { syntheticSet, filesSet, packFrame, simHelperSource } = require('./frames');

let out;
const log = (m) => out && out.appendLine(`[${new Date().toISOString()}] ${m}`);

/** The "daemon" side: a ws server on 127.0.0.1:<random>. Logs every handshake's Origin. */
class FrameServer {
  constructor() {
    this.key = crypto.randomBytes(8).toString('hex');
    this.handshakes = [];
    this.http = http.createServer((_, res) => { res.writeHead(404); res.end(); });
    this.wss = new WebSocketServer({ noServer: true, perMessageDeflate: false });
    this.http.on('upgrade', (req, socket, head) => {
      const url = new URL(req.url, 'http://x');
      const info = { origin: req.headers.origin ?? null, userAgent: req.headers['user-agent'], path: url.pathname, keyOk: url.searchParams.get('key') === this.key };
      this.handshakes.push(info);
      log(`ws upgrade: origin=${info.origin} path=${info.path} keyOk=${info.keyOk} ua=${info.userAgent}`);
      if (!info.keyOk) { socket.destroy(); return; }
      this.wss.handleUpgrade(req, socket, head, (ws) => this.wss.emit('connection', ws, req));
    });
    this.wss.on('connection', (ws) => this.stream(ws));
  }
  listen() { return new Promise((r) => this.http.listen(0, '127.0.0.1', () => { this.port = this.http.address().port; r(); })); }

  /** Streams frames at `fps` until the socket closes. Latest frame wins: if the socket still has more than one
   * frame buffered, the tick is skipped (counted as skipped at the source). */
  stream(ws) {
    const cfg = this.config;
    let seq = 0, sent = 0, skipped = 0, bytes = 0;
    const send = (w, h, jpegBuf) => {
      if (ws.readyState !== WebSocket.OPEN) return;
      if (ws.bufferedAmount > jpegBuf.length * 1.5) { skipped++; return; }
      const f = packFrame(seq++, w, h, jpegBuf);
      bytes += f.length; sent++;
      ws.send(f, { binary: true });
    };
    let timer, child;
    if (cfg.source === 'sim-helper') {
      child = simHelperSource(cfg.simHelper, cfg.udid, send, (l) => log(`sim-helper: ${l}`));
    } else {
      const set = cfg.source === 'files' ? filesSet(cfg.dir) : syntheticSet(cfg.width, cfg.height);
      let i = 0;
      const period = 1000 / cfg.fps;
      let next = Date.now();
      const tick = () => {
        send(cfg.width, cfg.height, set.frames[i++ % set.frames.length]);
        next += period;
        timer = setTimeout(tick, Math.max(0, next - Date.now()));
      };
      tick();
    }
    ws.on('message', (m) => log(`from webview: ${String(m).slice(0, 200)}`));
    ws.on('close', () => { clearTimeout(timer); child?.kill(); this.lastStats = { sent, skipped, bytes }; });
  }
  close() { for (const c of this.wss.clients) c.terminate(); this.http.close(); }
}

function html(webview, opts) {
  const nonce = crypto.randomBytes(16).toString('base64');
  const connect = opts.csp === 'none' ? `'none'` : `ws://127.0.0.1:${opts.port}`;
  const script = webview.asWebviewUri(vscode.Uri.joinPath(opts.extUri, 'media', 'view.js'));
  return `<!DOCTYPE html><html><head><meta charset="utf-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'nonce-${nonce}'; style-src ${webview.cspSource} 'unsafe-inline'; img-src ${webview.cspSource} data: blob:; connect-src ${connect};">
<style>body{margin:0;background:#111}canvas{max-width:100%;max-height:100vh;display:block;margin:auto}</style>
</head><body><canvas id="c"></canvas>
<script nonce="${nonce}">window.SPIKE=${JSON.stringify({ transport: opts.transport, url: `ws://127.0.0.1:${opts.port}/frames/main?key=${opts.key}`, durationMs: opts.durationMs })};</script>
<script nonce="${nonce}" src="${script}"></script></body></html>`;
}

/** The webview view (sidebar) is resolved lazily; tests wait for it here. */
class ViewProvider {
  constructor() { this.waiters = []; }
  resolveWebviewView(view) { this.view = view; this.waiters.splice(0).forEach((w) => w(view)); }
  get() { return this.view ? Promise.resolve(this.view) : new Promise((r) => this.waiters.push(r)); }
}

/** postMessage transport: the extension host is a ws client of the frame server (as it would be of the daemon)
 * and forwards each frame as an ArrayBuffer. At most two postMessage calls outstanding; extra frames are
 * dropped (latest wins). */
function relay(port, key, webview) {
  const ws = new WebSocket(`ws://127.0.0.1:${port}/frames/main?key=${key}`, { perMessageDeflate: false });
  ws.binaryType = 'nodebuffer';
  const stats = { relayed: 0, dropped: 0, postMs: [] };
  let inFlight = 0;
  ws.on('message', (data) => {
    if (inFlight >= 2) { stats.dropped++; return; }
    inFlight++;
    // Copy into a fresh ArrayBuffer (a Node Buffer may be a view on a shared pool).
    const ab = data.buffer.slice(data.byteOffset, data.byteOffset + data.byteLength);
    const t0 = performance.now();
    webview.postMessage({ type: 'frame', data: ab }).then(() => {
      inFlight--; stats.relayed++; stats.postMs.push(performance.now() - t0);
    }, () => { inFlight--; });
  });
  return { stats, close: () => ws.close() };
}

async function run(context, provider, args) {
  const opts = { surface: 'panel', transport: 'ws', width: 1206, height: 2622, fps: 60, durationMs: 10000, csp: 'ok', source: 'synthetic', ...args };
  const server = new FrameServer();
  server.config = opts;
  await server.listen();
  const set = opts.source === 'synthetic' ? syntheticSet(opts.width, opts.height) : opts.source === 'files' ? filesSet(opts.dir) : null;
  if (opts.source === 'files') { opts.width = set.width; opts.height = set.height; }
  let webview, panel;
  if (opts.surface === 'panel') {
    panel = vscode.window.createWebviewPanel('spikeFrames.panel', 'Spike device', vscode.ViewColumn.One, {
      enableScripts: true, retainContextWhenHidden: true, localResourceRoots: [vscode.Uri.joinPath(context.extensionUri, 'media')],
    });
    webview = panel.webview;
  } else {
    await vscode.commands.executeCommand('spikeFrames.view.focus');
    const view = await provider.get();
    view.webview.options = { enableScripts: true, localResourceRoots: [vscode.Uri.joinPath(context.extensionUri, 'media')] };
    webview = view.webview;
  }
  const cpu0 = process.cpuUsage(), wall0 = Date.now();
  const result = await new Promise((resolve) => {
    let rel;
    const timeout = setTimeout(() => resolve({ error: 'timeout waiting for webview result' }), opts.durationMs + 30000);
    const sub = webview.onDidReceiveMessage((m) => {
      if (m.type === 'log') log(`webview: ${m.text}`);
      if (m.type === 'ready' && opts.transport === 'postMessage') rel = relay(server.port, server.key, webview);
      if (m.type === 'result') {
        clearTimeout(timeout); sub.dispose();
        const relayStats = rel && { relayed: rel.stats.relayed, droppedInHost: rel.stats.dropped, postMessageResolveMsAvg: avg(rel.stats.postMs) };
        rel?.close();
        resolve({ ...m.result, relay: relayStats });
      }
    });
    webview.html = html(webview, { ...opts, port: server.port, key: server.key, extUri: context.extensionUri });
  });
  const cpu = process.cpuUsage(cpu0), wall = Date.now() - wall0;
  // Extension host process CPU (frame server + relay share it here; in the product the server is the daemon).
  const extHostCpuPct = +(((cpu.user + cpu.system) / 1000 / wall) * 100).toFixed(1);
  await new Promise((r) => setTimeout(r, 300));
  const summary = { extHostCpuPct,
    surface: opts.surface, transport: opts.transport, csp: opts.csp, source: opts.source, size: `${opts.width}x${opts.height}`,
    jpegBytesAvg: set ? Math.round(avg(set.frames.map((f) => f.length))) : undefined,
    jpegEncodeMsInJs: set ? Math.round(set.encodeMs) : undefined,
    handshakes: server.handshakes, server: server.lastStats, ...result,
  };
  server.close();
  panel?.dispose();
  if (opts.surface === 'view') webview.html = '<html><body>idle</body></html>';
  log(`RESULT ${JSON.stringify(summary)}`);
  return summary;
}

const avg = (a) => (a.length ? +(a.reduce((x, y) => x + y, 0) / a.length).toFixed(2) : null);

function activate(context) {
  out = vscode.window.createOutputChannel('Spike Frames');
  const provider = new ViewProvider();
  context.subscriptions.push(
    vscode.window.registerWebviewViewProvider('spikeFrames.view', provider, { webviewOptions: { retainContextWhenHidden: true } }),
    vscode.commands.registerCommand('spikeFrames.run', (args) => run(context, provider, args || {})),
  );
}

module.exports = { activate, deactivate() {} };
