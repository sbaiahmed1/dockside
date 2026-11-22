import { describe, expect, it } from "vitest";
import { audit } from "../src/a11y";
import { motionIssues } from "../src/motion";

function node(partial: any) {
  return { tag: 5, type: "RCTView", stateNode: null, return: null, child: null, sibling: null, memoizedProps: {}, ...partial };
}
function link(parent: any, children: any[]) {
  parent.child = children[0] ?? null;
  children.forEach((c, i) => { c.return = parent; c.sibling = children[i + 1] ?? null; });
  return parent;
}
function screen(children: any[], frames: Map<any, number[]>, hit: () => any = () => null) {
  const rootView = { getBoundingClientRect: () => ({ x: 0, y: 0, width: 400, height: 800 }), measure: (cb: any) => cb(0, 0, 400, 800, 0, 0) };
  const rootHost = node({ stateNode: rootView });
  const rootFiber = node({ tag: 3 });
  link(rootFiber, [rootHost]);
  link(rootHost, children);
  for (const [fiber] of frames) fiber.stateNode = { node: fiber, canonical: { publicInstance: null } };
  return {
    __REACT_DEVTOOLS_GLOBAL_HOOK__: {
      renderers: new Map([[1, { rendererConfig: { getInspectorDataForViewAtPoint: (_r: any, _x: number, _y: number, cb: (d: any) => void) => cb({ closestInstance: hit(), hierarchy: [{ name: "View" }] }) } }]]),
      getFiberRoots: () => new Set([{ current: rootFiber }]),
    },
    nativeFabricUIManager: { getBoundingClientRect: (n: any) => frames.get(n) ?? null },
  };
}
const video = (player: any, props: any = {}) => {
  const view = node({ tag: 1, type: function VideoView() {}, memoizedProps: { player, ...props } });
  const host = node({ type: "ExpoVideoView", memoizedProps: {} });
  link(view, [host]);
  return { view, host };
};

describe("media", () => {
  it("reports videos without captions, and videos it could not check", () => {
    const none = video({ status: "readyToPlay", availableSubtitleTracks: [] });
    // expo-video wraps its native view in an inner component too: reported once.
    const inner = node({ tag: 0, type: function Video() {}, memoizedProps: {} });
    link(inner, [none.host]);
    link(none.view, [inner]);
    const captioned = video({ status: "readyToPlay", availableSubtitleTracks: [{ language: "en" }] });
    const loading = video({ status: "loading", availableSubtitleTracks: [] });
    const frames = new Map<any, number[]>([[none.host, [0, 0, 400, 200]], [captioned.host, [0, 220, 400, 200]], [loading.host, [0, 440, 400, 200]]]);
    const { issues } = audit(screen([none.view, captioned.view, loading.view], frames), { minTarget: 44 });
    const found = issues.filter((i) => i.rule === "video-captions").map((i) => `${i.frame!.y}:${i.severity}`);
    expect(found).toEqual(["0:warning", "440:info"]);
  });

  it("maps moving regions to components, skipping what can be paused or is essential", async () => {
    const banner = node({ tag: 0, type: function PulsingBanner() {}, memoizedProps: {} });
    const bannerView = node({ memoizedProps: {} });
    link(banner, [bannerView]);
    bannerView._debugOwner = banner;
    const player = video({ status: "readyToPlay", availableSubtitleTracks: [] }); // native controls: can be paused
    const spinner = node({ tag: 0, type: function ActivityIndicator() {}, memoizedProps: {} });
    const spinnerView = node({ memoizedProps: {} });
    link(spinner, [spinnerView]);
    const frames = new Map<any, number[]>([[bannerView, [0, 0, 400, 100]], [player.host, [0, 200, 400, 200]], [spinnerView, [180, 500, 40, 40]]]);
    let target: any = null;
    const global = screen([banner, player.view, spinner], frames, () => target);
    const at = async (fiber: any, y: number, h: number) => {
      target = fiber;
      return motionIssues(global, [{ x: 0, y: y / 800, width: 1, height: h / 800, seconds: 7 }], "ios");
    };
    const moving = await at(bannerView, 0, 100);
    expect(moving.map((i) => [i.rule, i.severity])).toEqual([["moving-content", "warning"]]);
    expect(moving[0].owners.map((o) => o.name)).toContain("PulsingBanner");
    expect(await at(player.host, 200, 200)).toEqual([]);
    expect(await at(spinnerView, 500, 40)).toEqual([]);
  });

  it("asks to check a pause control when the screen has one", async () => {
    const banner = node({ memoizedProps: {} });
    const pause = node({ memoizedProps: { accessible: true, accessibilityRole: "button", accessibilityLabel: "Pause animation", onResponderRelease: () => {} } });
    const frames = new Map<any, number[]>([[banner, [0, 0, 400, 100]], [pause, [0, 120, 120, 48]]]);
    const issues = await motionIssues(screen([banner, pause], frames, () => banner), [{ x: 0, y: 0, width: 1, height: 0.125, seconds: 7 }], "ios");
    expect(issues.map((i) => i.severity)).toEqual(["info"]);
    expect(issues[0].message).toContain("Pause animation");
  });
  it("reports flashing even in a pausable video, and Reduce Motion only for animations", async () => {
    const player = video({ status: "readyToPlay", availableSubtitleTracks: [] });
    const banner = node({ memoizedProps: {} });
    const frames = new Map<any, number[]>([[player.host, [0, 0, 400, 200]], [banner, [0, 300, 400, 100]]]);
    let target: any = player.host;
    const global = screen([player.view, banner], frames, () => target);
    const flash = await motionIssues(global, [{ x: 0, y: 0, width: 1, height: 0.25, seconds: 5, kind: "flashing" }], "ios");
    expect(flash.map((i) => [i.rule, i.severity])).toEqual([["flashing", "error"]]);
    expect(await motionIssues(global, [{ x: 0, y: 0, width: 1, height: 0.25, seconds: 7, kind: "reduce-motion" }], "ios")).toEqual([]);
    target = banner;
    const reduce = await motionIssues(global, [{ x: 0, y: 0.375, width: 1, height: 0.125, seconds: 7, kind: "reduce-motion" }], "ios");
    expect(reduce.map((i) => [i.rule, i.severity])).toEqual([["reduce-motion", "warning"]]);
  });
  it("separates a moving banner from a video next to it in the same region", async () => {
    const bannerView = node({ memoizedProps: {} });
    const player = video({ status: "readyToPlay", availableSubtitleTracks: [] });
    const frames = new Map<any, number[]>([[bannerView, [0, 0, 120, 90]], [player.host, [136, 0, 160, 90]]]);
    const global = screen([bannerView, player.view], frames, () => null);
    // The hit test answers by x: the banner on the left, the video on the right.
    global.__REACT_DEVTOOLS_GLOBAL_HOOK__.renderers = new Map([[1, { rendererConfig: { getInspectorDataForViewAtPoint: (_r: any, x: number, _y: number, cb: (d: any) => void) =>
      cb({ closestInstance: x < 128 ? bannerView : player.host, hierarchy: [{ name: "View" }] }) } }]]) as any;
    const issues = await motionIssues(global, [{ x: 0, y: 0, width: 296 / 400, height: 90 / 800, seconds: 7 }], "android");
    expect(issues.map((i) => i.frame)).toEqual([{ x: 0, y: 0, width: 120, height: 90 }]);
  });
});
