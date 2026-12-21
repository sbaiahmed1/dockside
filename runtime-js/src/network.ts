import type { Runtime } from "./bridge";

/**
 * Fallback network capture for apps whose runtime has no CDP Network domain: wraps
 * XMLHttpRequest (which React Native's fetch is built on) and WebSocket, and reports events shaped
 * like the CDP ones so the IDE handles both sources the same way.
 */

let nextId = 1;
const MAX_BODY = 512 * 1024;

function now(): number {
  return Date.now() / 1000;
}

function truncate(body: unknown): string | undefined {
  if (body == null) return undefined;
  if (typeof body === "string") return body.length > MAX_BODY ? body.slice(0, MAX_BODY) : body;
  try {
    const text = JSON.stringify(body);
    return text.length > MAX_BODY ? text.slice(0, MAX_BODY) : text;
  } catch {
    return String(body);
  }
}

function headersToRecord(headers: any): Record<string, string> {
  const result: Record<string, string> = {};
  if (!headers) return result;
  try {
    if (typeof headers.forEach === "function" && !Array.isArray(headers)) {
      headers.forEach((value: string, key: string) => (result[key] = String(value)));
    } else if (Array.isArray(headers)) {
      for (const [key, value] of headers) result[key] = String(value);
    } else {
      for (const key of Object.keys(headers)) result[key] = String(headers[key]);
    }
  } catch {
    // unreadable headers
  }
  return result;
}

function parseHeaders(raw: string): Record<string, string> {
  const headers: Record<string, string> = {};
  for (const line of raw.split(/\r?\n/)) {
    const index = line.indexOf(":");
    if (index > 0) headers[line.slice(0, index).trim()] = line.slice(index + 1).trim();
  }
  return headers;
}

/** A frame of a CDP stack trace: lineNumber and columnNumber 0-based. */
export interface CallFrame {
  functionName: string;
  url: string;
  lineNumber: number;
  columnNumber: number;
}

const MAX_INITIATOR_FRAMES = 30;

/**
 * The CDP `initiator` of a request made now: the JavaScript stack that called fetch or XMLHttpRequest.send,
 * from an Error's stack text. Hermes writes `at name (url:line:column)`, or `at name (address at url:line:offset)`
 * for a frame of compiled bytecode; JavaScriptCore writes `name@url:line:column`. A column is 1-based and an
 * offset 0-based, as React Native's parseErrorStack reads them. Frames without a location in the app (native
 * code, Hermes's own InternalBytecode.js, evaluated in no file) are left out; the IDE maps the rest to source files.
 */
export function initiatorOf(stack: unknown): { type: "script"; stack: { callFrames: CallFrame[] } } | undefined {
  if (typeof stack !== "string") return undefined;
  const callFrames: CallFrame[] = [];
  for (const raw of stack.split("\n")) {
    const line = raw.trim();
    let name = "";
    let where = line;
    if (line.startsWith("at ")) {
      where = line.slice(3);
      const open = where.lastIndexOf(" (");
      if (open >= 0 && where.endsWith(")")) {
        name = where.slice(0, open);
        where = where.slice(open + 2, -1);
      }
    } else {
      const at = line.indexOf("@");
      if (at < 0) continue;
      name = line.slice(0, at);
      where = line.slice(at + 1);
    }
    const bytecode = where.startsWith("address at ");
    if (bytecode) where = where.slice("address at ".length);
    const m = /^(.*):(\d+):(\d+)$/.exec(where);
    if (!m || !m[1]) continue;
    if (bytecode && /(^|\/)InternalBytecode\.js$/.test(m[1])) continue;
    callFrames.push({ functionName: name, url: m[1], lineNumber: Number(m[2]) - 1, columnNumber: bytecode ? Number(m[3]) : Math.max(0, Number(m[3]) - 1) });
    if (callFrames.length >= MAX_INITIATOR_FRAMES) break;
  }
  return callFrames.length ? { type: "script", stack: { callFrames } } : undefined;
}

function initiatorHere() {
  try {
    return initiatorOf(new Error().stack);
  } catch {
    return undefined;
  }
}

/** Network conditions set by the IDE: its proxy, and the hosts that must not go through it (the bundler). */
export interface NetConditions {
  proxy: string | null;
  exclude: string[];
}

/** The proxy URL for [url], or null when it goes out directly. */
export function routeThroughProxy(global: any, url: unknown): string | null {
  const cfg: NetConditions | undefined = global.__DOCKSIDE_NET__;
  if (!cfg?.proxy || typeof url !== "string" || !/^https?:\/\//.test(url)) return null;
  if (url.startsWith(cfg.proxy)) return null;
  const host = url.replace(/^https?:\/\//, "").split(/[/?#]/)[0];
  if (cfg.exclude.some((h) => host === h)) return null;
  return `${cfg.proxy}/p?u=${encodeURIComponent(url)}`;
}

export function installNetworkInterception(runtime: Runtime, global: any): boolean {
  const XHR = global.XMLHttpRequest;
  if (typeof XHR !== "function") return false;
  const proto = XHR.prototype;
  // The app's own functions, kept from the first patch: a newer runtime (plugin update, or a JS
  // context that outlived the IDE's session) patches again from them, never on top of an old patch.
  const originals = (global.__DOCKSIDE_NETWORK_ORIGINALS__ ??= {
    open: proto.open,
    send: proto.send,
    setRequestHeader: proto.setRequestHeader,
    fetch: global.fetch,
    WebSocket: global.WebSocket,
  });
  const tag = runtime.build ?? "dev";
  if (global.__DOCKSIDE_NETWORK_PATCHED__ === tag) return true;
  global.__DOCKSIDE_NETWORK_PATCHED__ = tag;

  const open = originals.open;
  const send = originals.send;
  const setRequestHeader = originals.setRequestHeader;

  // Requests made by our fetch wrapper are reported once, by the wrapper, even when the app's fetch
  // is implemented on top of XMLHttpRequest.
  let insideFetch = 0;

  proto.open = function (this: any, method: string, url: string, ...rest: unknown[]) {
    this.__dockside = insideFetch > 0 ? undefined : { id: `js-${nextId++}`, method, url, headers: {} as Record<string, string> };
    this.__docksideUrl = url;
    return open.call(this, method, url, ...rest);
  };

  const originalFetch = originals.fetch;
  if (typeof originalFetch === "function") {
    global.fetch = function (this: unknown, input: any, init?: any) {
      const id = `fetch-${nextId++}`;
      const url = typeof input === "string" ? input : (input?.url ?? String(input));
      const method = String(init?.method ?? input?.method ?? "GET").toUpperCase();
      runtime.send("network", {
        method: "Network.requestWillBeSent",
        params: {
          requestId: id,
          timestamp: now(),
          type: "Fetch",
          request: { url, method, headers: headersToRecord(init?.headers ?? input?.headers), postData: truncate(init?.body) },
          initiator: initiatorHere(),
        },
      });
      let promise: any;
      // Expo's fetch is native (not built on XMLHttpRequest): conditions and mocks route it here.
      const args: any[] = Array.from(arguments);
      const routed = routeThroughProxy(global, url);
      if (routed) {
        if (typeof input === "string" || (input && typeof input === "object" && !("method" in input))) args[0] = routed;
        else if (typeof global.Request === "function") args[0] = new global.Request(routed, input);
      }
      insideFetch++;
      try {
        promise = originalFetch.apply(this, args as any);
      } finally {
        insideFetch--;
      }
      const finished = (body?: string) =>
        runtime.send("network", {
          method: "Network.loadingFinished",
          params: { requestId: id, timestamp: now(), encodedDataLength: body?.length ?? 0, body },
        });
      return promise.then(
        (response: any) => {
          const headers = headersToRecord(response?.headers);
          runtime.send("network", {
            method: "Network.responseReceived",
            params: {
              requestId: id,
              timestamp: now(),
              type: "Fetch",
              response: {
                url,
                status: response?.status,
                statusText: response?.statusText ?? "",
                headers,
                mimeType: (headers["content-type"] ?? headers["Content-Type"] ?? "").split(";")[0],
              },
            },
          });
          try {
            response
              .clone()
              .text()
              .then((text: string) => finished(truncate(text)), () => finished());
          } catch {
            finished();
          }
          return response;
        },
        (error: any) => {
          runtime.send("network", {
            method: "Network.loadingFailed",
            params: { requestId: id, timestamp: now(), errorText: String(error?.message ?? error), canceled: error?.name === "AbortError" },
          });
          throw error;
        },
      );
    };
  }

  proto.setRequestHeader = function (this: any, name: string, value: string) {
    if (this.__dockside) this.__dockside.headers[name] = value;
    return setRequestHeader.call(this, name, value);
  };

  proto.send = function (this: any, body?: unknown) {
    // Network conditions and mocks: the request goes through the IDE's proxy, which throttles it,
    // drops it, answers it or holds it (React Native's XHR sends to its _url field).
    const routed = routeThroughProxy(global, this.__docksideUrl);
    if (routed && "_url" in this) this._url = routed;
    const info = this.__dockside;
    if (info) {
      runtime.send("network", {
        method: "Network.requestWillBeSent",
        params: {
          requestId: info.id,
          timestamp: now(),
          wallTime: now(),
          type: "XHR",
          request: { url: info.url, method: info.method, headers: info.headers, postData: truncate(body) },
          initiator: initiatorHere(),
        },
      });
      this.addEventListener?.("readystatechange", () => {
        if (this.readyState === 2) {
          runtime.send("network", {
            method: "Network.responseReceived",
            params: {
              requestId: info.id,
              timestamp: now(),
              type: "XHR",
              response: {
                url: info.url,
                status: this.status,
                statusText: this.statusText,
                headers: parseHeaders(this.getAllResponseHeaders?.() ?? ""),
                mimeType: (this.getResponseHeader?.("content-type") ?? "").split(";")[0],
              },
            },
          });
        }
      });
      this.addEventListener?.("load", () => {
        let responseBody: string | undefined;
        try {
          responseBody = truncate(this.responseType === "" || this.responseType === "text" ? this.responseText : this.response);
        } catch {
          responseBody = undefined;
        }
        runtime.send("network", {
          method: "Network.loadingFinished",
          params: { requestId: info.id, timestamp: now(), encodedDataLength: responseBody?.length ?? 0, body: responseBody },
        });
      });
      const failed = (reason: string) => () =>
        runtime.send("network", {
          method: "Network.loadingFailed",
          params: { requestId: info.id, timestamp: now(), errorText: reason, canceled: reason === "Canceled" },
        });
      this.addEventListener?.("error", failed("Network error"));
      this.addEventListener?.("timeout", failed("Timed out"));
      this.addEventListener?.("abort", failed("Canceled"));
    }
    return send.call(this, body);
  };

  const WS = originals.WebSocket;
  if (typeof WS === "function") {
    global.WebSocket = function (this: any, url: string, protocols?: unknown, options?: unknown) {
      const socket = new WS(url, protocols, options);
      const id = `ws-${nextId++}`;
      runtime.send("network", { method: "Network.webSocketCreated", params: { requestId: id, url } });
      const frame = (method: string) => (event: any) =>
        runtime.send("network", {
          method,
          params: { requestId: id, timestamp: now(), response: { opcode: 1, payloadData: truncate(event?.data) ?? "" } },
        });
      socket.addEventListener?.("message", frame("Network.webSocketFrameReceived"));
      socket.addEventListener?.("close", () =>
        runtime.send("network", { method: "Network.webSocketClosed", params: { requestId: id, timestamp: now() } }),
      );
      const originalSend = socket.send.bind(socket);
      socket.send = (data: unknown) => {
        frame("Network.webSocketFrameSent")({ data });
        return originalSend(data);
      };
      return socket;
    } as any;
    global.WebSocket.prototype = WS.prototype;
    Object.assign(global.WebSocket, { CONNECTING: 0, OPEN: 1, CLOSING: 2, CLOSED: 3 });
  }
  return true;
}

export function installNetwork(runtime: Runtime, global: any) {
  runtime.register("netConditions", (args: NetConditions | null) => {
    global.__DOCKSIDE_NET__ = args?.proxy ? { proxy: args.proxy, exclude: args.exclude ?? [] } : undefined;
    return true;
  });
  runtime.register("enableNetworkInterception", () => installNetworkInterception(runtime, global));
}
