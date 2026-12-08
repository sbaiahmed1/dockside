// CDP logging proxy between a debugger frontend (js-debug) and a Hermes target behind Metro's inspector proxy.
// Serves DevTools discovery like Dockside's CdpProxy (/json/list, /json/version, ws /devtools/page/<id>) and
// records every command, its response or error, and the events.
//
// mode "raw":      pure pass-through (what does Hermes do with js-debug's commands, unaided?)
// mode "dockside-maps-only": only the sourcePaths=url-server -> absolute rewrite.
// mode "dockside": the fix-ups Dockside's CdpProxy.kt applies (urlRegex -> url, call frame urls,
//                  sourcePaths=absolute source maps, Runtime/Log/Network/Page.disable answered locally).
const http = require('http');
const fs = require('fs');
const { WebSocketServer, WebSocket } = require('ws');

const PAGE_ID = 'dockside-app';

async function pickTarget(metroPort) {
  const res = await fetch(`http://127.0.0.1:${metroPort}/json/list`);
  const list = await res.json();
  const modern = list.filter((t) => t.reactNative?.capabilities?.nativePageReloads);
  const t = (modern.length ? modern : list).at(-1);
  if (!t) throw new Error('no inspector target on Metro :' + metroPort);
  return t;
}

async function startProxy({ metroPort, port = 0, mode = 'raw', logFile, versionWs = false }) {
  fs.writeFileSync(logFile, '');
  // Synchronous appends: the log must survive the test VS Code exiting abruptly.
  const write = (o) => fs.appendFileSync(logFile, JSON.stringify({ t: Date.now(), ...o }) + '\n');
  const summary = { mode, commands: {}, errors: [], events: {}, swallowed: {}, rewritten: [], http: [], target: null };
  let target;

  const server = http.createServer(async (req, res) => {
    summary.http.push(req.url);
    write({ http: req.url });
    const p = req.url.split('?')[0].replace(/\/$/, '');
    const wsUrl = `ws://127.0.0.1:${server.address().port}/devtools/page/${PAGE_ID}`;
    if (p === '/json' || p === '/json/list') {
      res.writeHead(200, { 'content-type': 'application/json' });
      res.end(JSON.stringify([{ id: PAGE_ID, type: 'page', title: target?.title ?? 'app', description: 'React Native (spike)', url: target?.url ?? '', webSocketDebuggerUrl: wsUrl }]));
    } else if (p === '/json/version') {
      res.writeHead(200, { 'content-type': 'application/json' });
      // versionWs: advertise the page socket as the "browser" endpoint too; js-debug's chrome attach only reads
      // /json/version (CdpProxy.kt does not include webSocketDebuggerUrl there).
      res.end(JSON.stringify({ Browser: 'Dockside/React Native', 'Protocol-Version': '1.3', ...(versionWs ? { webSocketDebuggerUrl: wsUrl } : {}) }));
    } else if (p === '/spike/summary') {
      res.writeHead(200, { 'content-type': 'application/json' });
      res.end(JSON.stringify(summary, null, 2));
    } else { res.writeHead(404); res.end(); }
  });
  const wss = new WebSocketServer({ server, perMessageDeflate: false });

  wss.on('connection', (front, req) => {
    // No await before the handlers are attached: js-debug sends its first commands right after the handshake.
    write({ frontendConnected: req.url });
    summary.target = { title: target.title, description: target.description, url: target.webSocketDebuggerUrl };
    // Metro / Expo CLI answer 401 unless the Origin is the inspector proxy's own host:port (as CdpClient.kt does).
    const u = new URL(target.webSocketDebuggerUrl);
    const up = new WebSocket(target.webSocketDebuggerUrl, { perMessageDeflate: false, maxPayload: 512 * 1024 * 1024, headers: { Origin: `http://${u.host}` } });
    const pending = new Map(); // id -> method
    const queue = [];
    const scriptUrls = new Set();
    const scriptUrlById = new Map();
    up.on('open', () => { write({ upstreamOpen: target.webSocketDebuggerUrl }); queue.splice(0).forEach((m) => up.send(m)); });
    up.on('close', (c) => { write({ upstreamClosed: c }); front.close(); });
    up.on('error', (e) => write({ upstreamError: String(e) }));
    front.on('close', () => { write({ frontendClosed: true }); up.close(); });
    const toUp = (s) => (up.readyState === WebSocket.OPEN ? up.send(s) : queue.push(s));

    front.on('message', (raw) => {
      let m = JSON.parse(String(raw));
      summary.commands[m.method] = (summary.commands[m.method] || 0) + 1;
      write({ dir: '>', id: m.id, method: m.method, params: m.method?.startsWith('Debugger.') ? m.params : trunc(m.params), sessionId: m.sessionId });
      pending.set(m.id, m.method);
      if (mode === 'dockside') {
        if (['Runtime.disable', 'Log.disable', 'Network.disable', 'Page.disable'].includes(m.method)) {
          summary.swallowed[m.method] = (summary.swallowed[m.method] || 0) + 1;
          front.send(JSON.stringify({ id: m.id, result: {} }));
          return;
        }
        if (m.method === 'Debugger.setBreakpointByUrl') {
          const p = m.params;
          if (p.urlRegex && !p.url) {
            let re; try { re = new RegExp(p.urlRegex); } catch { re = null; }
            const url = re && [...scriptUrls].find((u) => re.test(u));
            if (!url) {
              summary.rewritten.push({ method: m.method, urlRegex: p.urlRegex, to: 'unresolved (no loaded script matches)' });
              front.send(JSON.stringify({ id: m.id, result: { breakpointId: `spike-unresolved-${m.id}`, locations: [] } }));
              return;
            }
            const { urlRegex, ...rest } = p;
            m = { ...m, params: { ...rest, url } };
            summary.rewritten.push({ method: m.method, urlRegex, to: url });
          }
        }
      }
      toUp(JSON.stringify(m));
    });

    up.on('message', (raw) => {
      const text = String(raw);
      let m = JSON.parse(text);
      if (m.id !== undefined) {
        const method = pending.get(m.id);
        pending.delete(m.id);
        if (m.error) {
          summary.errors.push({ method, error: m.error });
          write({ dir: '<', id: m.id, method, error: m.error });
        } else write({ dir: '<', id: m.id, method, result: trunc(m.result, 600) });
        front.send(text);
        return;
      }
      summary.events[m.method] = (summary.events[m.method] || 0) + 1;
      if (m.method === 'Debugger.scriptParsed') {
        const { url, scriptId, sourceMapURL } = m.params;
        if (url) { scriptUrls.add(url); scriptUrlById.set(scriptId, url); }
        write({ dir: 'event', method: m.method, scriptId, url, sourceMapURL: sourceMapURL && sourceMapURL.slice(0, 300) });
        if ((mode === 'dockside' || mode === 'dockside-maps-only') && sourceMapURL && sourceMapURL.includes('sourcePaths=url-server')) {
          m.params.sourceMapURL = sourceMapURL.replace('sourcePaths=url-server', 'sourcePaths=absolute');
          summary.rewritten.push({ method: 'scriptParsed.sourceMapURL', to: 'sourcePaths=absolute' });
          front.send(JSON.stringify(m));
          return;
        }
      } else if (m.method === 'Debugger.paused') {
        const f = m.params.callFrames?.[0];
        write({ dir: 'event', method: m.method, reason: m.params.reason, top: f && { fn: f.functionName, url: f.url, loc: f.location }, hitBreakpoints: m.params.hitBreakpoints });
        if (mode === 'dockside') {
          for (const cf of m.params.callFrames || []) if (!cf.url && scriptUrlById.has(cf.location.scriptId)) cf.url = scriptUrlById.get(cf.location.scriptId);
          front.send(JSON.stringify(m));
          return;
        }
      } else if (m.method !== 'Runtime.consoleAPICalled') {
        write({ dir: 'event', method: m.method, params: trunc(m.params, 300) });
      }
      front.send(text);
    });
  });

  target = await pickTarget(metroPort);
  return new Promise((resolve) => server.listen(port, '127.0.0.1', () => {
    const p = server.address().port;
    resolve({ port: p, webSocketUrl: `ws://127.0.0.1:${p}/devtools/page/${PAGE_ID}`, summary, close: () => { for (const c of wss.clients) c.terminate(); server.close(); } });
  }));
}

function trunc(v, n = 400) {
  if (v === undefined) return undefined;
  const s = JSON.stringify(v);
  return s.length > n ? s.slice(0, n) + '…' : v;
}

module.exports = { startProxy, pickTarget };
