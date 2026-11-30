import type { Runtime } from "./bridge";
import { creationSite, type CreationSite, devtoolsHook, displayName, type Fiber } from "./fiber";
import { idOf } from "./tree";

/**
 * The JavaScript side of the performance monitor: frames per second of the JS thread (how often
 * requestAnimationFrame runs), how busy the thread is (how late timers fire), the Hermes heap, and
 * React commits with the components that took the longest.
 */

export interface PerfSample {
  /** When the sample window ended (ms since epoch). */
  t: number;
  jsFps: number;
  /** Share of the window the JS thread was blocked (0..1), from timer lateness. */
  jsLoad: number;
  /** Hermes heap in use (bytes), when known. */
  heap: number | null;
  commits: number;
  /** The longest time between two frames in the window (ms): a dropped-frame stall. */
  longestFrame: number;
}

export interface CommitComponent {
  id: number;
  name: string;
  /** Time spent rendering this component itself (ms). */
  ms: number;
  site: CreationSite;
}

export interface SlowCommit {
  t: number;
  /** The whole commit's render time (ms). */
  ms: number;
  components: CommitComponent[];
}

const COMPOSITE = new Set([0, 1, 11, 14, 15]);
/** A frame at 60 Hz: commits slower than this drop frames. */
export const SLOW_COMMIT_MS = 16;

/** Components that rendered in a commit (new, or with new props or state), slowest first. */
export function renderedComponents(root: Fiber, limit = 5): CommitComponent[] {
  const out: CommitComponent[] = [];
  const stack: Fiber[] = root.child ? [root.child] : [];
  while (stack.length > 0) {
    const f = stack.pop()! as any;
    if (COMPOSITE.has(f.tag) && typeof f.selfBaseDuration === "number") {
      const alt = f.alternate;
      const rendered = !alt || alt.memoizedProps !== f.memoizedProps || alt.memoizedState !== f.memoizedState;
      if (rendered && f.selfBaseDuration > 0.05) out.push({ id: idOf(f), name: displayName(f), ms: f.selfBaseDuration, site: creationSite(f) });
    }
    if (f.sibling) stack.push(f.sibling);
    if (f.child) stack.push(f.child);
  }
  return out.sort((a, b) => b.ms - a.ms).slice(0, limit);
}

export class PerfMonitor {
  samples: PerfSample[] = [];
  slow: SlowCommit[] = [];
  private frames = 0;
  private lastFrame = 0;
  private longest = 0;
  private late = 0;
  private commits = 0;
  private windowStart = 0;
  running = false;
  private timers: any[] = [];

  constructor(private global: any) {}

  start() {
    if (this.running) return;
    this.running = true;
    const g = this.global;
    this.windowStart = Date.now();
    const raf = typeof g.requestAnimationFrame === "function" ? g.requestAnimationFrame.bind(g) : null;
    const frame = () => {
      if (!this.running) return;
      this.frames++;
      const now = Date.now();
      if (this.lastFrame > 0) this.longest = Math.max(this.longest, now - this.lastFrame);
      this.lastFrame = now;
      raf?.(frame);
    };
    raf?.(frame);
    // A 50 ms timer that fires late means the thread was busy for that long.
    let expected = Date.now() + 50;
    this.timers.push(this.global.setInterval(() => {
      const now = Date.now();
      this.late += Math.max(0, now - expected);
      expected = now + 50;
    }, 50));
    this.timers.push(this.global.setInterval(() => this.flush(), 500));
    this.watchCommits();
  }

  stop() {
    this.running = false;
    this.timers.forEach((t) => this.global.clearInterval(t));
    this.timers = [];
  }

  /** Closes the current sample window. */
  flush(now = Date.now()) {
    const span = Math.max(1, now - this.windowStart);
    let heap: number | null = null;
    try {
      const stats = this.global.HermesInternal?.getInstrumentedStats?.();
      heap = typeof stats?.js_heapSize === "number" ? stats.js_heapSize : typeof stats?.js_allocatedBytes === "number" ? stats.js_allocatedBytes : null;
    } catch {
      heap = null;
    }
    this.samples.push({ t: now, jsFps: Math.round((this.frames * 1000) / span), jsLoad: Math.min(1, this.late / span), heap, commits: this.commits, longestFrame: this.longest });
    if (this.samples.length > 600) this.samples.splice(0, this.samples.length - 600);
    this.frames = 0;
    this.late = 0;
    this.commits = 0;
    this.longest = 0;
    this.windowStart = now;
  }

  /** Records a commit: its duration and, when it is slow, the components that took the time. */
  commit(root: any, now = Date.now()) {
    this.commits++;
    const current = root?.current;
    const ms = typeof current?.actualDuration === "number" ? current.actualDuration : null;
    if (ms === null || ms < SLOW_COMMIT_MS) return;
    this.slow.push({ t: now, ms, components: renderedComponents(current) });
    if (this.slow.length > 100) this.slow.splice(0, this.slow.length - 100);
  }

  /** Follows commits (for the profiler too, without sampling). */
  watch() {
    this.watchCommits();
  }

  private watchCommits() {
    const hook = devtoolsHook(this.global);
    if (!hook || hook.__docksidePerf) return;
    hook.__docksidePerf = true;
    const original = hook.onCommitFiberRoot;
    const g = this.global;
    hook.onCommitFiberRoot = function (this: unknown, rendererId: unknown, root: unknown, ...rest: unknown[]) {
      try {
        // The current monitor: a newer runtime (plugin update) replaces it, the hook stays.
        const monitor = g.__DOCKSIDE_PERF__;
        if (monitor?.running) monitor.commit(root);
        const profiler = g.__DOCKSIDE_PROFILER__;
        if (profiler?.recording) profiler.commit(root);
      } catch {
        // never interfere with the app
      }
      return original?.call(this, rendererId, root, ...rest);
    };
  }

  since(t: number) {
    return { samples: this.samples.filter((s) => s.t > t), slow: this.slow.filter((c) => c.t > t), now: Date.now() };
  }
}

export function installPerf(runtime: Runtime, global: any) {
  const existing = global.__DOCKSIDE_PERF__;
  if (existing && !(existing instanceof PerfMonitor)) existing.stop?.();
  const monitor: PerfMonitor = existing instanceof PerfMonitor ? existing : (global.__DOCKSIDE_PERF__ = new PerfMonitor(global));
  runtime.register("perfStart", () => {
    monitor.start();
    return { now: Date.now() };
  });
  runtime.register("perfStop", () => {
    monitor.stop();
    return true;
  });
  runtime.register("perfSamples", (args: { since?: number }) => monitor.since(args?.since ?? 0));
  const profiler: RenderProfiler = global.__DOCKSIDE_PROFILER__ instanceof RenderProfiler ? global.__DOCKSIDE_PROFILER__ : (global.__DOCKSIDE_PROFILER__ = new RenderProfiler());
  runtime.register("profileStart", () => {
    monitor.watch();
    profiler.start();
    return true;
  });
  runtime.register("profileStop", () => profiler.stop());
  runtime.register("startupTiming", () => startupTiming(global));
}

// ---- Render profiler ----

export interface ProfiledComponent {
  name: string;
  renders: number;
  totalMs: number;
  maxMs: number;
  /** Why it rendered, with how often: "mount", "props: count", "state", "context", "parent". */
  reasons: Record<string, number>;
  site: CreationSite;
  id: number;
}

/** The context values a fiber read, in order (React keeps them in its dependencies list). */
function contextValues(f: any): unknown[] {
  const out: unknown[] = [];
  for (let c = f?.dependencies?.firstContext; c && out.length < 20; c = c.next) out.push(c.memoizedValue);
  return out;
}

/** Whether a fiber rendered in the last commit: new props or state objects, or a changed context. */
export function didRender(f: any): boolean {
  const alt = f.alternate;
  if (!alt) return true;
  if (alt.memoizedProps !== f.memoizedProps || alt.memoizedState !== f.memoizedState) return true;
  const now = contextValues(f);
  const before = contextValues(alt);
  return now.some((v, i) => v !== before[i]);
}

/** Why a component rendered: "mount", "props: <name>", "hook <n>", "state", "context" or "parent". */
export function renderReason(f: any): string[] {
  const alt = f.alternate;
  if (!alt) return ["mount"];
  const reasons: string[] = [];
  const props = f.memoizedProps ?? {};
  const before = alt.memoizedProps ?? {};
  if (props !== before && typeof props === "object" && typeof before === "object") {
    const keys = new Set([...Object.keys(props), ...Object.keys(before)]);
    for (const k of keys) {
      if (k === "children" || props[k] === before[k]) continue;
      const a = props[k];
      const b = before[k];
      // A new object or function with the same content: the parent makes it again on each render.
      let same = false;
      if (typeof a === "function" && typeof b === "function") same = a.toString() === b.toString();
      else if (a && b && typeof a === "object" && typeof b === "object") {
        try {
          same = JSON.stringify(a) === JSON.stringify(b);
        } catch {
          same = false;
        }
      }
      reasons.push(same ? `props: ${k} (new ${typeof a === "function" ? "function" : "object"}, same value)` : `props: ${k}`);
    }
  }
  if (f.memoizedState !== alt.memoizedState) {
    if (f.tag === 1) reasons.push("state");
    else {
      // Function components keep their hooks as a linked list: the index tells which one changed.
      let index = 0;
      for (let h = f.memoizedState, o = alt.memoizedState; h && index < 50; h = h.next, o = o?.next, index++) {
        if (o && h.memoizedState === o.memoizedState) continue;
        const value = h.memoizedState;
        // Effects, refs and memo caches are bookkeeping, not causes.
        if (value && typeof value === "object" && ("create" in value || "current" in value || "destroy" in value || "deps" in value)) continue;
        if (Array.isArray(value) && value.length === 2 && Array.isArray(value[1])) continue; // useMemo / useCallback [value, deps]
        reasons.push(`hook ${index + 1}`);
      }
    }
  }
  const nowCtx = contextValues(f);
  const beforeCtx = contextValues(alt);
  if (nowCtx.some((v, i) => v !== beforeCtx[i])) reasons.push("context");
  if (reasons.length === 0) reasons.push("parent");
  return reasons;
}

export class RenderProfiler {
  recording = false;
  started = 0;
  commits: { t: number; ms: number; rendered: number }[] = [];
  components = new Map<string, ProfiledComponent>();

  start(now = Date.now()) {
    this.recording = true;
    this.started = now;
    this.commits = [];
    this.components.clear();
  }

  stop() {
    this.recording = false;
    return this.result();
  }

  commit(root: any, now = Date.now()) {
    if (!this.recording) return;
    const current = root?.current;
    if (!current) return;
    let rendered = 0;
    const stack: any[] = current.child ? [current.child] : [];
    while (stack.length > 0) {
      const f = stack.pop();
      // React Native's development overlay (LogBox) is not the app.
      if (COMPOSITE.has(f.tag) && /^LogBox/.test(displayName(f))) {
        if (f.sibling) stack.push(f.sibling);
        continue;
      }
      if (COMPOSITE.has(f.tag)) {
        if (didRender(f)) {
          const reasons = renderReason(f);
          const name = displayName(f);
          const site = creationSite(f);
          const key = `${name}@${site.stack?.split("\n")[1] ?? site.source?.file ?? ""}`;
          const entry = this.components.get(key) ?? { name, renders: 0, totalMs: 0, maxMs: 0, reasons: {}, site, id: idOf(f) };
          const ms = typeof f.selfBaseDuration === "number" ? f.selfBaseDuration : 0;
          entry.renders++;
          entry.totalMs += ms;
          entry.maxMs = Math.max(entry.maxMs, ms);
          for (const r of reasons) entry.reasons[r] = (entry.reasons[r] ?? 0) + 1;
          this.components.set(key, entry);
          rendered++;
        }
      }
      if (f.sibling) stack.push(f.sibling);
      if (f.child) stack.push(f.child);
    }
    this.commits.push({ t: now, ms: typeof current.actualDuration === "number" ? current.actualDuration : 0, rendered });
  }

  result() {
    const components = [...this.components.values()].sort((a, b) => b.totalMs - a.totalMs).slice(0, 200);
    return { started: this.started, commits: this.commits, components };
  }
}

/** React Native's startup marks (new architecture), on the performance.now() clock, with that clock's "now". */
export function startupTiming(global: any) {
  const perf = global.performance;
  const timing = perf?.rnStartupTiming;
  const out: Record<string, number | null> = {};
  for (const k of ["startTime", "endTime", "initializeRuntimeStart", "initializeRuntimeEnd", "executeJavaScriptBundleEntryPointStart", "executeJavaScriptBundleEntryPointEnd"]) {
    const v = timing?.[k];
    out[k] = typeof v === "number" && v > 0 ? v : null;
  }
  const bundleStart = global.__BUNDLE_START_TIME__;
  out.bundleStart = typeof bundleStart === "number" ? bundleStart : null;
  // The same instant on both clocks, to turn marks into wall-clock times.
  out.now = typeof perf?.now === "function" ? perf.now() : null;
  out.date = Date.now();
  return out;
}
