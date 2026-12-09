import type { Runtime } from "./bridge";
import { type Fiber, fiberRoots } from "./fiber";

/**
 * Router integration for React Navigation (and Expo Router, which is built on it): finds the
 * navigation container's ref through the fiber tree, reports the current route and navigates.
 */

/** Expo Router's imperative `router` (navigate, back…), when the app uses Expo Router. */
function expoRouter(global: any): any {
  const metro = global.__r;
  const modules = typeof metro?.getModules === "function" ? metro.getModules() : null;
  let found: any = null;
  modules?.forEach((m: any, id: number) => {
    if (found || !/node_modules\/expo-router\/build\/(imperative-api|index)\.js$/.test(m?.verboseName ?? "")) return;
    try {
      const exports = m.isInitialized ? m.publicModule?.exports : metro(id);
      if (exports?.router) found = exports.router;
    } catch {
      // not loadable
    }
  });
  return found;
}

export interface NavigationRef {
  getRootState(): any;
  getCurrentRoute?(): any;
  navigate(...args: any[]): void;
  goBack?(): void;
  canGoBack?(): boolean;
  addListener?(event: string, callback: () => void): () => void;
}

function isNavigationRef(value: any): value is NavigationRef {
  return !!value && typeof value.getRootState === "function" && typeof value.navigate === "function";
}

function refOf(fiber: Fiber & { ref?: any }): NavigationRef | null {
  for (const candidate of [fiber.ref, fiber.memoizedProps?.ref]) {
    if (candidate && typeof candidate === "object" && isNavigationRef(candidate.current)) return candidate.current;
  }
  // Class-based containers keep the API on the instance.
  if (fiber.stateNode && isNavigationRef(fiber.stateNode)) return fiber.stateNode;
  return null;
}

/**
 * The outermost navigation container in the app, if any. The most recently mounted root comes
 * first: the app's root is re-run when a preview closes or Android recreates the activity, and the
 * old container is gone.
 */
export function findNavigationRef(global: any, limit = 20000): NavigationRef | null {
  const roots = fiberRoots(global);
  for (let i = roots.length - 1; i >= 0; i--) {
    const root = roots[i];
    if (!root.current?.child) continue; // unmounted
    const stack: Fiber[] = [root.current];
    let visited = 0;
    while (stack.length > 0 && visited++ < limit) {
      const fiber = stack.pop()!;
      const ref = refOf(fiber as any);
      if (ref) return ref;
      if (fiber.sibling) stack.push(fiber.sibling);
      if (fiber.child) stack.push(fiber.child);
    }
  }
  return null;
}

export interface RouteInfo {
  /** Route names from the root navigator to the focused screen. */
  names: string[];
  params: unknown;
  canGoBack: boolean;
  /** With Expo Router: the screen's path ("/shop/12"), worked out from the route names. */
  path?: string;
}

/**
 * The Expo Router path of a route: its file-based names without the root, groups ("(tabs)") and
 * "index", with dynamic segments filled from the params.
 */
export function routePath(names: string[], params: any): string {
  const parts: string[] = [];
  for (const name of names) {
    if (name === "__root") continue;
    for (const segment of name.split("/")) {
      if (!segment || segment === "index" || /^\(.*\)$/.test(segment) || segment.startsWith("+") || segment === "_layout") continue;
      const rest = /^\[\.\.\.(.+)\]$/.exec(segment);
      const one = /^\[(.+)\]$/.exec(segment);
      if (rest) {
        const value = params?.[rest[1]];
        parts.push(...(Array.isArray(value) ? value.map(String) : value != null ? [String(value)] : []));
      } else if (one) {
        const value = params?.[one[1]];
        if (value != null) parts.push(encodeURIComponent(String(value)));
      } else parts.push(segment);
    }
  }
  return "/" + parts.join("/");
}

/** Follows the focused route through nested navigators. */
export function focusedRoute(state: any): RouteInfo {
  const names: string[] = [];
  let params: unknown = undefined;
  let node = state;
  while (node && Array.isArray(node.routes) && node.routes.length > 0) {
    const route = node.routes[node.index ?? node.routes.length - 1];
    if (!route) break;
    names.push(route.name);
    params = route.params;
    node = route.state;
  }
  return { names, params, canGoBack: false };
}

/** Every route name reachable from the current state (navigators list theirs in routeNames). */
export function routeNames(state: any, prefix: string[] = [], out: string[][] = []): string[][] {
  if (!state) return out;
  const names: string[] = state.routeNames ?? (state.routes ?? []).map((r: any) => r.name);
  for (const name of names) {
    out.push([...prefix, name]);
    const child = (state.routes ?? []).find((r: any) => r.name === name)?.state;
    if (child) routeNames(child, [...prefix, name], out);
  }
  return out;
}

export function installRouter(runtime: Runtime, global: any) {
  let ref: NavigationRef | null = null;
  let unsubscribe: (() => void) | null = null;

  let expo: any = undefined;
  const expoRouterOnce = () => (expo === undefined || expo === null ? (expo = expoRouter(global)) : expo);

  function current(): RouteInfo | null {
    if (!ref) return null;
    const info = focusedRoute(ref.getRootState());
    info.canGoBack = typeof ref.canGoBack === "function" ? !!ref.canGoBack() : false;
    if (expoRouterOnce()) info.path = routePath(info.names, info.params);
    return info;
  }

  /** The current container; when the app was re-mounted, the listener moves to the new one. */
  function attach(): NavigationRef | null {
    const found = findNavigationRef(global);
    if (found === ref) return ref;
    unsubscribe?.();
    unsubscribe = null;
    ref = found;
    if (ref && typeof ref.addListener === "function") {
      unsubscribe = ref.addListener("state", () => {
        try {
          runtime.send("route", current());
        } catch {
          // ignore
        }
      });
    }
    return ref;
  }

  /** The app's navigation container is mounted and can navigate. */
  function navigationReady(): boolean {
    const found = attach();
    return !!found && (typeof (found as any).isReady !== "function" || !!(found as any).isReady());
  }

  runtime.register("routerState", () => {
    if (!attach()) return null;
    const state = ref!.getRootState();
    return { current: current(), routes: routeNames(state).map((names) => names.join("/")) };
  });
  runtime.register("routerBack", () => {
    if (!attach() || typeof ref!.goBack !== "function") return false;
    if (typeof ref!.canGoBack === "function" && !ref!.canGoBack()) return false;
    ref!.goBack();
    return true;
  });
  runtime.register("routerNavigate", (args: { names: string[]; params?: unknown }) => {
    if (!attach()) return false;
    // Nested navigation: navigate(parent, { screen: child, params: { screen: grandchild, ... } }).
    const names = args.names;
    if (names.length === 0) return false;
    let params: any = args.params;
    for (let i = names.length - 1; i > 0; i--) params = { screen: names[i], params };
    ref!.navigate(names[0], params);
    return true;
  });
  // Expo Router: navigate by path inside the app ("/explore"), as a <Link> would. A deep link would
  // also work, but iOS asks the user before following one.
  // Returns false only when the app has no Expo Router (then a deep link is the way); a path no
  // navigator shows is handled (nothing happens) rather than sent as a deep link.
  runtime.register("routerOpenPath", async (args: { path: string }) => {
    const router = expoRouterOnce();
    if (!router || typeof router.navigate !== "function") return false;
    // Just after a reload the root layout is not mounted yet and navigate does nothing: wait for it (up to 5 s).
    for (let i = 0; i < 50 && !navigationReady(); i++) await new Promise((r) => global.setTimeout(r, 100));
    try {
      router.navigate(args.path);
    } catch {
      // no screen for this path
    }
    return true;
  });
  runtime.register("routerDetach", () => {
    unsubscribe?.();
    unsubscribe = null;
    ref = null;
    return true;
  });
}
