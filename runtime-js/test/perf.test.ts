import { describe, expect, it } from "vitest";
import { PerfMonitor, renderedComponents } from "../src/perf";

function fiber(partial: any) {
  return { tag: 0, type: function C() {}, return: null, child: null, sibling: null, alternate: null, memoizedProps: {}, memoizedState: null, ...partial };
}

describe("performance monitor", () => {
  it("names the components a slow commit spent its time in, skipping those that did not render", () => {
    const slowList = fiber({ type: function SlowList() {}, selfBaseDuration: 40 });
    const row = fiber({ type: function Row() {}, selfBaseDuration: 3 });
    const props = {};
    const same = fiber({ type: function Header() {}, selfBaseDuration: 12, memoizedProps: props });
    same.alternate = { memoizedProps: props, memoizedState: null };
    slowList.child = row;
    slowList.sibling = same;
    const root = fiber({ tag: 3, child: slowList, actualDuration: 50 });
    expect(renderedComponents(root as any).map((c) => [c.name, c.ms])).toEqual([["SlowList", 40], ["Row", 3]]);

    const monitor = new PerfMonitor({});
    monitor.running = true;
    monitor.commit({ current: { ...root, actualDuration: 5 } }, 1000);
    monitor.commit({ current: root }, 2000);
    expect(monitor.slow.map((c) => [c.t, c.ms, c.components[0].name])).toEqual([[2000, 50, "SlowList"]]);
  });

  it("turns frames, timer lateness and commits into samples", () => {
    const g = { HermesInternal: { getInstrumentedStats: () => ({ js_heapSize: 12_000_000 }) } };
    const monitor = new PerfMonitor(g) as any;
    monitor.windowStart = 0;
    monitor.frames = 30;
    monitor.late = 250;
    monitor.commits = 4;
    monitor.flush(1000);
    monitor.longest = 120;
    monitor.flush(1000);
    monitor.samples.shift();
    expect(monitor.samples).toEqual([{ t: 1000, jsFps: 0, jsLoad: 0, heap: 12_000_000, commits: 0, longestFrame: 120 }]);
    expect(monitor.since(500).samples).toHaveLength(1);
    expect(monitor.since(1000).samples).toHaveLength(0);
  });
});

describe("render profiler", () => {
  it("tells why components rendered and adds up their time", async () => {
    const { RenderProfiler, renderReason } = await import("../src/perf");
    const style = { fontSize: 16 };
    const fn = () => 1;
    const counter = fiber({ type: function Counter() {}, selfBaseDuration: 2, memoizedProps: { count: 2 } });
    counter.alternate = { memoizedProps: { count: 1 }, memoizedState: null };
    const label = fiber({ type: function Label() {}, selfBaseDuration: 1, memoizedProps: { style: { fontSize: 16 }, onPress: () => 1 } });
    label.alternate = { memoizedProps: { style, onPress: fn }, memoizedState: null };
    const hookB = { memoizedState: 5, next: null };
    const hookA = { memoizedState: { current: 1 }, next: hookB };
    const own = fiber({ type: function Clock() {}, selfBaseDuration: 3, memoizedState: { memoizedState: { current: 1 }, next: { memoizedState: 6, next: null } } });
    own.alternate = { memoizedProps: own.memoizedProps, memoizedState: hookA };
    const props = {};
    const still = fiber({ type: function Still() {}, memoizedProps: props });
    still.alternate = { memoizedProps: props, memoizedState: null };
    expect(renderReason(counter)).toEqual(["props: count"]);
    expect(renderReason(label)).toEqual(["props: style (new object, same value)", "props: onPress (new function, same value)"]);
    expect(renderReason(own)).toEqual(["hook 2"]);
    counter.sibling = label;
    label.sibling = own;
    own.sibling = still;
    const root = fiber({ tag: 3, child: counter, actualDuration: 6 });
    const profiler = new RenderProfiler();
    profiler.start(0);
    profiler.commit({ current: root }, 10);
    profiler.commit({ current: root }, 20);
    const result = profiler.stop();
    expect(result.commits.map((c) => c.rendered)).toEqual([3, 3]);
    expect(result.components.map((c) => [c.name, c.renders, c.totalMs])).toEqual([["Clock", 2, 6], ["Counter", 2, 4], ["Label", 2, 2]]);
    expect(result.components[0].reasons).toEqual({ "hook 2": 2 });
  });
});
