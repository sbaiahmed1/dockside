import { describe, expect, it } from "vitest";
import { createRuntime } from "../src/bridge";
import { installNetworkInterception } from "../src/network";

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
