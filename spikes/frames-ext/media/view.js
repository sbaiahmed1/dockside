// Webview side: receive frames (WebSocket or postMessage), decode with createImageBitmap, draw on a canvas in
// requestAnimationFrame, and report fps / latency back to the extension after durationMs.
(function () {
  const vscode = acquireVsCodeApi();
  const cfg = window.SPIKE;
  const canvas = document.getElementById('c');
  const ctx = canvas.getContext('2d');
  const post = (m) => vscode.postMessage(m);
  const logMsg = (text) => post({ type: 'log', text });

  const s = { received: 0, decoded: 0, drawn: 0, droppedBeforeDecode: 0, bytes: 0, decodeMs: [], latencyMs: [], rafTicks: 0, wsOpenMs: null, wsError: null, wsClose: null };
  let start = null;
  let pending = null; // latest undecoded frame (latest wins)
  let decoding = false;
  let ready = null; // decoded bitmap waiting to be drawn

  function onFrame(ab) {
    if (start === null) start = performance.now();
    s.received++; s.bytes += ab.byteLength;
    if (pending) s.droppedBeforeDecode++;
    pending = ab;
    pump();
  }

  async function pump() {
    if (decoding || !pending) return;
    decoding = true;
    const ab = pending; pending = null;
    const dv = new DataView(ab);
    const w = dv.getUint32(8), h = dv.getUint32(12), sentAt = dv.getFloat64(16);
    const t0 = performance.now();
    try {
      const bmp = await createImageBitmap(new Blob([new Uint8Array(ab, 24)], { type: 'image/jpeg' }));
      s.decodeMs.push(performance.now() - t0);
      s.decoded++;
      if (ready) ready.bmp.close();
      ready = { bmp, w, h, sentAt };
    } catch (e) {
      logMsg('decode error ' + e);
    }
    decoding = false;
    pump();
  }

  function raf() {
    s.rafTicks++;
    if (ready) {
      const f = ready; ready = null;
      if (canvas.width !== f.w) { canvas.width = f.w; canvas.height = f.h; }
      ctx.drawImage(f.bmp, 0, 0);
      f.bmp.close();
      s.drawn++;
      s.latencyMs.push(Date.now() - f.sentAt);
    }
    requestAnimationFrame(raf);
  }
  requestAnimationFrame(raf);

  const t0 = performance.now();
  let ws;
  if (cfg.transport === 'ws') {
    try {
      ws = new WebSocket(cfg.url);
      ws.binaryType = 'arraybuffer';
      ws.onopen = () => { s.wsOpenMs = +(performance.now() - t0).toFixed(1); ws.send(JSON.stringify({ t: 'visible', v: true })); };
      ws.onerror = () => { s.wsError = 'error event'; };
      ws.onclose = (e) => { s.wsClose = { code: e.code, reason: e.reason, wasClean: e.wasClean }; };
      ws.onmessage = (e) => onFrame(e.data);
    } catch (e) {
      s.wsError = 'constructor threw: ' + e;
    }
  } else {
    window.addEventListener('message', (e) => {
      const m = e.data;
      if (m && m.type === 'frame') {
        if (!(m.data instanceof ArrayBuffer)) { s.wrongType = Object.prototype.toString.call(m.data); return; }
        onFrame(m.data);
      }
    });
  }
  // CSP violations are reported in the page; record them.
  document.addEventListener('securitypolicyviolation', (e) => { s.cspViolation = `${e.violatedDirective} blocked ${e.blockedURI}`; });
  post({ type: 'ready' });

  setTimeout(() => {
    const secs = start === null ? 0 : (performance.now() - start) / 1000;
    const pct = (a, p) => { if (!a.length) return null; const b = [...a].sort((x, y) => x - y); return +b[Math.min(b.length - 1, Math.floor(b.length * p))].toFixed(1); };
    const avg = (a) => (a.length ? +(a.reduce((x, y) => x + y, 0) / a.length).toFixed(1) : null);
    const result = {
      seconds: +secs.toFixed(2),
      receivedFps: secs ? +(s.received / secs).toFixed(1) : 0,
      decodedFps: secs ? +(s.decoded / secs).toFixed(1) : 0,
      drawnFps: secs ? +(s.drawn / secs).toFixed(1) : 0,
      rafFps: secs ? +(s.rafTicks / secs).toFixed(1) : 0,
      mbitPerSec: secs ? +((s.bytes * 8) / secs / 1e6).toFixed(1) : 0,
      droppedBeforeDecode: s.droppedBeforeDecode,
      decodeMsAvg: avg(s.decodeMs), decodeMsP95: pct(s.decodeMs, 0.95),
      sendToDrawMsAvg: avg(s.latencyMs), sendToDrawMsP50: pct(s.latencyMs, 0.5), sendToDrawMsP95: pct(s.latencyMs, 0.95),
      wsOpenMs: s.wsOpenMs, wsError: s.wsError, wsClose: s.wsClose, cspViolation: s.cspViolation, wrongType: s.wrongType,
      visibility: document.visibilityState,
    };
    if (ws) ws.close();
    post({ type: 'result', result });
  }, cfg.durationMs);
})();
