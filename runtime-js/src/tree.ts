import type { Runtime } from "./bridge";
import {
  creationSite,
  devtoolsHook,
  displayName,
  type Fiber,
  fiberRoots,
  HOST_COMPONENT,
  hostBox,
  renderers,
} from "./fiber";
import { rootHostInstance } from "./inspector";
import { isDevOverlay, isInactiveScreen, selectedTabOf } from "./a11y";

/** React work tags shown as components (function, class, forwardRef, memo). */
const FUNCTION_COMPONENT = 0;
const CLASS_COMPONENT = 1;
const FORWARD_REF = 11;
const MEMO = 14;
const SIMPLE_MEMO = 15;
const COMPONENT_TAGS = new Set([FUNCTION_COMPONENT, CLASS_COMPONENT, FORWARD_REF, MEMO, SIMPLE_MEMO]);

const MAX_NODES = 5000;
const NOTIFY_MS = 400;

type AnyFiber = Fiber & { alternate?: AnyFiber | null; memoizedState?: any; key?: string | null; tag: number };

export interface TreeNode {
  id: number;
  name: string;
  key?: string;
  host: boolean;
  children: TreeNode[];
}

// ---- Stable ids: a fiber and its alternate (React double-buffers fibers) share one id. ----

const ids = new WeakMap<object, number>();
const fibers = new Map<number, AnyFiber>();
let nextId = 1;

export function idOf(fiber: AnyFiber): number {
  let id = ids.get(fiber) ?? (fiber.alternate ? ids.get(fiber.alternate) : undefined);
  if (id === undefined) id = nextId++;
  ids.set(fiber, id);
  if (fiber.alternate) ids.set(fiber.alternate, id);
  fibers.set(id, fiber);
  return id;
}

/**
 * The fiber for an id in the tree that is currently committed. Found by walking down from the
 * committed roots: `child`/`sibling` links there are always current, whereas `return` links of
 * subtrees React skipped while rendering can still point into the previous tree.
 */
export function fiberOf(global: any, id: number): AnyFiber | null {
  if (!fibers.has(id)) return null;
  const stack: AnyFiber[] = [];
  for (const root of fiberRoots(global)) if (root.current) stack.push(root.current);
  let visited = 0;
  while (stack.length > 0 && visited < 50000) {
    const fiber = stack.pop()!;
    visited++;
    // React makes a fiber's alternate on its first update: it shares the id of the fiber it copies.
    const known = ids.get(fiber) ?? (fiber.alternate ? ids.get(fiber.alternate as object) : undefined);
    if (known === id) {
      ids.set(fiber, id);
      fibers.set(id, fiber);
      return fiber;
    }
    if (fiber.sibling) stack.push(fiber.sibling as AnyFiber);
    if (fiber.child) stack.push(fiber.child as AnyFiber);
  }
  return null;
}

// ---- Tree ----

function isComponent(fiber: AnyFiber, includeHost: boolean): boolean {
  return COMPONENT_TAGS.has(fiber.tag) || (includeHost && fiber.tag === HOST_COMPONENT);
}

/** The components under the app's roots; fibers that are not shown hand their children up. */
export function componentTree(global: any, includeHost: boolean): { roots: TreeNode[]; truncated: boolean } {
  let count = 0;
  let truncated = false;
  function collect(fiber: AnyFiber | null, out: TreeNode[]) {
    for (let node = fiber; node; node = node.sibling as AnyFiber | null) {
      if (count >= MAX_NODES) {
        truncated = true;
        return;
      }
      if (isComponent(node, includeHost)) {
        count++;
        const item: TreeNode = { id: idOf(node), name: displayName(node), host: node.tag === HOST_COMPONENT, children: [] };
        if (node.key != null) item.key = String(node.key);
        out.push(item);
        collect(node.child as AnyFiber | null, item.children);
      } else {
        collect(node.child as AnyFiber | null, out);
      }
    }
  }
  const roots: TreeNode[] = [];
  for (const root of fiberRoots(global)) collect(root.current?.child ?? null, roots);
  return { roots, truncated };
}

// ---- Creation sites (to find the element made by a line of JSX) ----

export interface ElementSite {
  id: number;
  name: string;
  host: boolean;
  /** The top of the creation stack (React 19): the JSX call is among the first frames. */
  stack?: string;
  source?: { file: string; line: number; column: number };
}

/**
 * Every component and native view on screen with where its JSX element was created. Screens kept
 * mounted but not shown (inactive tabs, stack screens below) and LogBox are left out: what they hold
 * is not on the device's screen.
 */
export function elementSites(global: any, limit = 4000): ElementSite[] {
  const out: ElementSite[] = [];
  const stack: { fiber: AnyFiber; tab: string | null }[] = [];
  for (const root of fiberRoots(global)) if (root.current?.child) stack.push({ fiber: root.current.child as AnyFiber, tab: null });
  while (stack.length > 0 && out.length < limit) {
    const { fiber, tab } = stack.pop()!;
    if (fiber.sibling) stack.push({ fiber: fiber.sibling as AnyFiber, tab });
    if (isInactiveScreen(fiber, tab) || isDevOverlay(fiber)) continue;
    if (fiber.child) stack.push({ fiber: fiber.child as AnyFiber, tab: selectedTabOf(fiber) ?? tab });
    if (!COMPONENT_TAGS.has(fiber.tag) && fiber.tag !== HOST_COMPONENT) continue;
    const site = creationSite(fiber);
    if (!site.stack && !site.source) continue;
    const item: ElementSite = { id: idOf(fiber), name: displayName(fiber), host: fiber.tag === HOST_COMPONENT };
    if (site.stack) item.stack = site.stack.split("\n").slice(0, 8).join("\n");
    if (site.source) item.source = site.source;
    out.push(item);
  }
  return out;
}

/** Which of [candidates] is [id] itself or contains it (React's parent chain), or null. */
export function ancestorAmong(global: any, id: number, candidates: number[]): number | null {
  const wanted = new Set(candidates);
  let fiber = fiberOf(global, id);
  for (let depth = 0; fiber && depth < 500; depth++) {
    const known = idOf(fiber);
    if (wanted.has(known)) return known;
    fiber = (fiber.return as AnyFiber | null) ?? null;
  }
  return null;
}

// ---- Values ----

export interface ValueNode {
  name: string;
  kind: "string" | "number" | "boolean" | "null" | "undefined" | "object" | "array" | "function" | "element" | "other";
  preview: string;
  /** Path below the section root, for editing. */
  path: Array<string | number>;
  editable: boolean;
  children?: ValueNode[];
}

const MAX_CHILDREN = 100;
const MAX_DEPTH = 4;

function elementName(value: any): string {
  const type = value?.type;
  if (typeof type === "string") return type;
  return type?.displayName || type?.name || (type?.render && (type.render.displayName || type.render.name)) || "Component";
}

export function describeValue(name: string, value: any, path: Array<string | number>, editable: boolean, depth = 0): ValueNode {
  const node = (kind: ValueNode["kind"], preview: string, canEdit = editable): ValueNode => ({ name, kind, preview, path, editable: canEdit });
  if (value === null) return node("null", "null");
  if (value === undefined) return node("undefined", "undefined");
  switch (typeof value) {
    case "string":
      return node("string", JSON.stringify(value.length > 500 ? value.slice(0, 500) + "…" : value));
    case "number":
      return node("number", String(value));
    case "boolean":
      return node("boolean", String(value));
    case "bigint":
      return node("other", `${value}n`, false);
    case "symbol":
      return node("other", String(value), false);
    case "function":
      return node("function", `ƒ ${value.name || "anonymous"}()`, false);
  }
  if (value && value.$$typeof && typeof value.$$typeof === "symbol" && "props" in value) {
    return node("element", `<${elementName(value)} />`, false);
  }
  if (value instanceof Date) return node("other", value.toISOString(), false);
  const isArray = Array.isArray(value);
  const keys = isArray ? value.map((_: unknown, i: number) => i) : Object.keys(value);
  const preview = isArray ? `Array(${value.length})` : `{${keys.slice(0, 4).join(", ")}${keys.length > 4 ? ", …" : ""}}`;
  const result = node(isArray ? "array" : "object", preview, false);
  if (depth < MAX_DEPTH) {
    result.children = keys.slice(0, MAX_CHILDREN).map((key: string | number) => {
      let child: any;
      try {
        child = value[key];
      } catch {
        child = undefined;
      }
      return describeValue(String(key), child, [...path, key], editable, depth + 1);
    });
  }
  return result;
}

// ---- Hooks ----

export interface HookInfo {
  /** Position in the component's hook list, as React's overrideHookState expects. */
  index: number;
  kind: "State" | "Reducer" | "Memo" | "Callback" | "Ref" | "Effect" | "Other";
  value: ValueNode;
}

function isEffect(state: any): boolean {
  return state && typeof state === "object" && "tag" in state && ("create" in state || "deps" in state);
}

export function describeHooks(fiber: AnyFiber): HookInfo[] {
  const hooks: HookInfo[] = [];
  let hook = fiber.tag === CLASS_COMPONENT ? null : fiber.memoizedState;
  let index = 0;
  while (hook && typeof hook === "object" && "next" in hook && hooks.length < 200) {
    const state = hook.memoizedState;
    let kind: HookInfo["kind"] = "Other";
    let shown: any = state;
    let editable = false;
    if (hook.queue && typeof hook.queue.dispatch === "function") {
      const reducerName = hook.queue.lastRenderedReducer?.name;
      kind = reducerName === "basicStateReducer" || !reducerName ? "State" : "Reducer";
      editable = true;
    } else if (isEffect(state)) {
      kind = "Effect";
      shown = state.deps === null || state.deps === undefined ? "runs after every render" : `deps: ${state.deps.length}`;
    } else if (Array.isArray(state) && state.length === 2 && (state[1] === null || Array.isArray(state[1]))) {
      kind = typeof state[0] === "function" ? "Callback" : "Memo";
      shown = state[0];
    } else if (state && typeof state === "object" && Object.keys(state).length === 1 && "current" in state) {
      kind = "Ref";
      shown = state.current;
    }
    hooks.push({ index, kind, value: describeValue(`${kind}`, shown, [], editable) });
    hook = hook.next;
    index++;
  }
  return hooks;
}

// ---- Details and editing ----

/**
 * Where a component is defined: React records where elements are created, not where component
 * functions are, so this is where the first element the component renders was created: a line in
 * its own body.
 */
export function definitionSite(fiber: AnyFiber) {
  const queue: AnyFiber[] = fiber.child ? [fiber.child as AnyFiber] : [];
  let visited = 0;
  while (queue.length > 0 && visited < 2000) {
    const node = queue.shift()!;
    visited++;
    const owner = node._debugOwner as AnyFiber | null | undefined;
    if (owner && (owner === fiber || owner === fiber.alternate)) {
      const site = creationSite(node);
      if (site.stack || site.source) return site;
    }
    for (let child = node.child as AnyFiber | null; child; child = child.sibling as AnyFiber | null) queue.push(child);
  }
  return null;
}

export function componentDetails(global: any, id: number) {
  const fiber = fiberOf(global, id);
  if (!fiber) return null;
  const props = fiber.memoizedProps ?? {};
  const propNodes = Object.keys(props)
    .filter((key) => key !== "children")
    .map((key) => describeValue(key, props[key], [key], true));
  if ("children" in props) propNodes.push(describeValue("children", props.children, ["children"], false));
  const classState =
    fiber.tag === CLASS_COMPONENT && fiber.stateNode?.state && typeof fiber.stateNode.state === "object"
      ? Object.keys(fiber.stateNode.state).map((key) => describeValue(key, fiber.stateNode.state[key], [key], true))
      : null;
  const owners: Array<{ id: number; name: string }> = [];
  for (let owner = fiber._debugOwner as AnyFiber | null | undefined; owner && owners.length < 20; owner = owner._debugOwner as AnyFiber | null) {
    owners.push({ id: idOf(owner), name: displayName(owner) });
  }
  return {
    id,
    name: displayName(fiber),
    key: fiber.key ?? null,
    host: fiber.tag === HOST_COMPONENT,
    props: propNodes,
    hooks: describeHooks(fiber),
    state: classState,
    owners,
    /** Where it is used (created by its owner). */
    ...creationSite(fiber),
    definition: definitionSite(fiber),
  };
}

function rendererFor(global: any): any {
  return renderers(global).find((r: any) => typeof r.overrideProps === "function") ?? null;
}

function setIn(target: any, path: Array<string | number>, value: any): any {
  if (path.length === 0) return value;
  const copy = Array.isArray(target) ? target.slice() : { ...target };
  copy[path[0]] = setIn(target?.[path[0]], path.slice(1), value);
  return copy;
}

export function editProp(global: any, id: number, path: Array<string | number>, value: any): boolean {
  const fiber = fiberOf(global, id);
  const renderer = rendererFor(global);
  if (!fiber || !renderer) return false;
  renderer.overrideProps(fiber, path, value);
  return true;
}

export function editHookState(global: any, id: number, index: number, path: Array<string | number>, value: any): boolean {
  const fiber = fiberOf(global, id);
  const renderer = rendererFor(global);
  if (!fiber || !renderer || typeof renderer.overrideHookState !== "function") return false;
  renderer.overrideHookState(fiber, index, path, value);
  return true;
}

export function editClassState(global: any, id: number, path: Array<string | number>, value: any): boolean {
  const fiber = fiberOf(global, id);
  const instance = fiber?.stateNode;
  if (!fiber || fiber.tag !== CLASS_COMPONENT || !instance || typeof instance.setState !== "function" || path.length === 0) return false;
  instance.setState({ [path[0]]: setIn(instance.state?.[path[0]], path.slice(1), value) });
  return true;
}

// ---- Highlight ----

/** The host views directly under a fiber (not their own host children). */
export function topHostFibers(fiber: AnyFiber): AnyFiber[] {
  const found: AnyFiber[] = [];
  function walk(node: AnyFiber | null) {
    for (let n = node; n && found.length < 50; n = n.sibling as AnyFiber | null) {
      if (n.tag === HOST_COMPONENT) found.push(n);
      else walk(n.child as AnyFiber | null);
    }
  }
  if (fiber.tag === HOST_COMPONENT) return [fiber];
  walk(fiber.child as AnyFiber | null);
  return found;
}

function measureBox(instance: any): { x: number; y: number; width: number; height: number } | null {
  try {
    if (instance && typeof instance.getBoundingClientRect === "function") {
      const r = instance.getBoundingClientRect();
      return { x: r.x ?? r.left, y: r.y ?? r.top, width: r.width, height: r.height };
    }
  } catch {
    // unmounted
  }
  return null;
}

/** The frame covering a component's views, and the root size, in density-independent pixels. */
export function componentFrame(global: any, id: number) {
  const fiber = fiberOf(global, id);
  const root = measureBox(rootHostInstance(global));
  if (!fiber || !root) return null;
  const boxes = topHostFibers(fiber)
    .map((host) => hostBox(global, host))
    .filter((b): b is NonNullable<typeof b> => !!b && b.width > 0 && b.height > 0);
  if (boxes.length === 0) return { frame: null, root: { width: root.width, height: root.height } };
  const left = Math.min(...boxes.map((b) => b.x));
  const top = Math.min(...boxes.map((b) => b.y));
  const right = Math.max(...boxes.map((b) => b.x + b.width));
  const bottom = Math.max(...boxes.map((b) => b.y + b.height));
  return { frame: { x: left, y: top, width: right - left, height: bottom - top }, root: { width: root.width, height: root.height } };
}

// ---- Install ----

export function installTree(runtime: Runtime, global: any) {
  let watching = false;
  let timer: unknown = null;

  global.__DOCKSIDE_TREE_SINK__ = () => {
    if (!watching || timer !== null) return;
    timer = setTimeout(() => {
      timer = null;
      if (watching) runtime.send("treeChanged", {});
    }, NOTIFY_MS);
  };

  function patchHook(): boolean {
    const hook = devtoolsHook(global);
    if (!hook) return false;
    if (hook.__docksideTree) return true;
    const original = hook.onCommitFiberRoot;
    hook.onCommitFiberRoot = function (this: unknown, ...args: unknown[]) {
      try {
        global.__DOCKSIDE_TREE_SINK__?.();
      } catch {
        // never interfere with React
      }
      return typeof original === "function" ? original.apply(this, args) : undefined;
    };
    hook.__docksideTree = true;
    return true;
  }

  runtime.register("componentTree", (args: { host?: boolean }) => componentTree(global, !!args?.host));
  runtime.register("componentDetails", (args: { id: number }) => componentDetails(global, args.id));
  runtime.register("componentFrame", (args: { id: number }) => componentFrame(global, args.id));
  runtime.register("elementSites", () => elementSites(global));
  runtime.register("ancestorAmong", (args: { id: number; candidates: number[] }) => ancestorAmong(global, args.id, args.candidates ?? []));
  runtime.register("editProp", (args: { id: number; path: Array<string | number>; value: any }) => editProp(global, args.id, args.path, args.value));
  runtime.register("editHookState", (args: { id: number; index: number; path: Array<string | number>; value: any }) =>
    editHookState(global, args.id, args.index, args.path, args.value));
  runtime.register("editClassState", (args: { id: number; path: Array<string | number>; value: any }) =>
    editClassState(global, args.id, args.path, args.value));
  runtime.register("watchTree", (on: boolean) => {
    watching = !!on;
    return watching && patchHook();
  });
}
