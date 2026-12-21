import { describe, expect, it } from "vitest";
import { createRuntime } from "../src/bridge";
import { initiatorOf, installNetworkInterception } from "../src/network";

function makeXHR() {
  return class FakeXHR {
    listeners: Record<string, Array<() => void>> = {};
    readyState = 0;
    status = 0;
    statusText = "";
    responseType = "";
    responseText = "";
    open(_m: string, _u: string) {}
    setRequestHeader(_n: string, _v: string) {}
    send(_body?: unknown) {}
    addEventListener(name: string, fn: () => void) {
      (this.listeners[name] ??= []).push(fn);
    }
    getAllResponseHeaders() {
      return "content-type: application/json\r\nx-a: 1";
    }
    getResponseHeader(name: string) {
      return name === "content-type" ? "application/json; charset=utf-8" : null;
    }
    fire(name: string) {
      (this.listeners[name] ?? []).forEach((fn) => fn());
    }
  };
}

describe("network interception", () => {
  it("reports request, response and completion with bodies", () => {
    const messages: any[] = [];
    const global: any = { XMLHttpRequest: makeXHR(), __dockside: (m: string) => messages.push(JSON.parse(m)) };
    const runtime = createRuntime(global);
    expect(installNetworkInterception(runtime, global)).toBe(true);

    const xhr: any = new global.XMLHttpRequest();
    xhr.open("POST", "https://api.example.com/items");
    xhr.setRequestHeader("Authorization", "Bearer x");
    xhr.send('{"a":1}');
    xhr.readyState = 2;
    xhr.status = 201;
    xhr.fire("readystatechange");
    xhr.responseText = '{"id":7}';
    xhr.fire("load");

    const events = messages.filter((m) => m.type === "network").map((m) => m.payload);
    expect(events.map((e) => e.method)).toEqual(["Network.requestWillBeSent", "Network.responseReceived", "Network.loadingFinished"]);
    expect(events[0].params.request).toMatchObject({ method: "POST", headers: { Authorization: "Bearer x" }, postData: '{"a":1}' });
    expect(events[1].params.response).toMatchObject({ status: 201, mimeType: "application/json", headers: { "x-a": "1" } });
    expect(events[2].params.body).toBe('{"id":7}');
    expect(new Set(events.map((e) => e.params.requestId)).size).toBe(1);
  });

  it("reports fetch once even when fetch uses XMLHttpRequest underneath", async () => {
    const messages: any[] = [];
    const global: any = { XMLHttpRequest: makeXHR(), __dockside: (m: string) => messages.push(JSON.parse(m)) };
    global.fetch = (url: string) => {
      const xhr = new global.XMLHttpRequest();
      xhr.open("GET", url);
      xhr.send();
      const response = {
        status: 200,
        statusText: "OK",
        headers: new Map([["content-type", "text/plain"]]),
        clone: () => ({ text: () => Promise.resolve("hello") }),
      };
      return Promise.resolve(response);
    };
    const runtime = createRuntime(global);
    installNetworkInterception(runtime, global);
    const response = await global.fetch("https://example.com/a", { method: "post", headers: { A: "1" }, body: "x" });
    expect(response.status).toBe(200);
    for (let i = 0; i < 5; i++) await Promise.resolve();
    const events = messages.filter((m) => m.type === "network").map((m) => m.payload);
    expect(events.map((e) => e.method)).toEqual(["Network.requestWillBeSent", "Network.responseReceived", "Network.loadingFinished"]);
    expect(events[0].params.request).toMatchObject({ url: "https://example.com/a", method: "POST", headers: { A: "1" }, postData: "x" });
    expect(events[1].params.response).toMatchObject({ status: 200, mimeType: "text/plain" });
    expect(events[2].params.body).toBe("hello");
  });

  it("installs once", () => {
    const global: any = { XMLHttpRequest: makeXHR() };
    const runtime = createRuntime(global);
    installNetworkInterception(runtime, global);
    const patched = global.XMLHttpRequest.prototype.send;
    installNetworkInterception(runtime, global);
    expect(global.XMLHttpRequest.prototype.send).toBe(patched);
  });
});

describe("request initiator", () => {
  it("reads Hermes stack text into 0-based CDP call frames, skipping frames with no location in the app", () => {
    const stack = [
      "Error",
      "    at fetch (native)",
      "    at loadUsers (http://127.0.0.1:8081/index.bundle//&platform=ios&dev=true:123:45)",
      "    at http://127.0.0.1:8081/index.bundle//&platform=ios&dev=true:200:7",
      "    at apply (native)",
      "    at ?anon_0_ (address at /app/InternalBytecode.js:1:1234)",
      "    at then (address at InternalBytecode.js:1:99)",
      "    at boot (address at /data/app/index.android.bundle:1:5678)",
      "    at anonymous (eval code)",
    ].join("\n");
    expect(initiatorOf(stack)).toEqual({
      type: "script",
      stack: {
        callFrames: [
          { functionName: "loadUsers", url: "http://127.0.0.1:8081/index.bundle//&platform=ios&dev=true", lineNumber: 122, columnNumber: 44 },
          { functionName: "", url: "http://127.0.0.1:8081/index.bundle//&platform=ios&dev=true", lineNumber: 199, columnNumber: 6 },
          { functionName: "boot", url: "/data/app/index.android.bundle", lineNumber: 0, columnNumber: 5678 },
        ],
      },
    });
    expect(initiatorOf("Error\n    at foo (native)")).toBeUndefined();
    expect(initiatorOf(undefined)).toBeUndefined();
    expect(initiatorOf(Array.from({ length: 50 }, (_, i) => `    at f${i} (http://h/b.js:${i + 1}:1)`).join("\n"))!.stack.callFrames).toHaveLength(30);
  });

  it("reads JavaScriptCore stack text", () => {
    const url = "http://127.0.0.1:8081/index.bundle//&platform=ios&dev=true";
    expect(initiatorOf([`loadUsers@${url}:123:45`, `@${url}:200:7`, "forEach@[native code]", "[native code]"].join("\n"))).toEqual({
      type: "script",
      stack: {
        callFrames: [
          { functionName: "loadUsers", url, lineNumber: 122, columnNumber: 44 },
          { functionName: "", url, lineNumber: 199, columnNumber: 6 },
        ],
      },
    });
  });

  it("sends the caller's stack with fetch and XMLHttpRequest requests", async () => {
    const messages: any[] = [];
    const global: any = { XMLHttpRequest: makeXHR(), __dockside: (m: string) => messages.push(JSON.parse(m)) };
    global.fetch = () => Promise.resolve({ status: 200, headers: new Map(), clone: () => ({ text: () => Promise.resolve("") }) });
    installNetworkInterception(createRuntime(global), global);
    const xhr: any = new global.XMLHttpRequest();
    xhr.open("GET", "https://api.example.com/a");
    xhr.send();
    await global.fetch("https://api.example.com/b");
    const sent = messages.filter((m) => m.type === "network" && m.payload.method === "Network.requestWillBeSent").map((m) => m.payload.params);
    expect(sent).toHaveLength(2);
    for (const params of sent) {
      expect(params.initiator.type).toBe("script");
      // Node's stack names this test file, as Hermes names the bundle.
      expect(params.initiator.stack.callFrames.some((f: any) => f.url.endsWith("network.test.ts"))).toBe(true);
    }
  });
});

describe("network conditions", () => {
  it("routes requests through the IDE's proxy, except the bundler", async () => {
    const { routeThroughProxy } = await import("../src/network");
    const g: any = { __DOCKSIDE_NET__: { proxy: "http://localhost:9000", exclude: ["localhost:8081"] } };
    expect(routeThroughProxy(g, "https://api.example.com/items?page=2")).toBe("http://localhost:9000/p?u=https%3A%2F%2Fapi.example.com%2Fitems%3Fpage%3D2");
    expect(routeThroughProxy(g, "http://localhost:8081/status")).toBeNull();
    expect(routeThroughProxy(g, "http://localhost:9000/p?u=x")).toBeNull();
    expect(routeThroughProxy({}, "https://api.example.com")).toBeNull();
  });
});
