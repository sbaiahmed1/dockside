import { describe, expect, it, vi } from "vitest";
import { copyText } from "../src/clipboard";

const app = (state: string, setString: unknown) => ({
  Clipboard: { setString },
  AppState: { getCurrentAppState: (done: (s: unknown) => void) => done({ app_state: state }) },
});

describe("copyText", () => {
  it("has the app copy, in both architectures", async () => {
    const set = vi.fn();
    const modules: Record<string, unknown> = app("active", set);
    expect(await copyText({ nativeModuleProxy: modules }, "é 🎉")).toBe(true);
    expect(await copyText({ __turboModuleProxy: (name: string) => modules[name] }, "two")).toBe(true);
    expect(set.mock.calls).toEqual([["é 🎉"], ["two"]]);
  });

  it("copies nothing when another app is in front, or without the modules", async () => {
    const set = vi.fn();
    expect(await copyText({ nativeModuleProxy: app("background", set) }, "x")).toBe(false);
    expect(await copyText({ nativeModuleProxy: { Clipboard: { setString: set } } }, "x")).toBe(false);
    expect(await copyText({}, "x")).toBe(false);
    expect(set).not.toHaveBeenCalled();
  });
});
