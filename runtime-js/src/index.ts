import { createRuntime, GLOBAL, type Runtime } from "./bridge";
import { installInspector } from "./inspector";
import { installPresentations } from "./presentations";
import { installNetwork, installNetworkInterception } from "./network";
import { installRenders } from "./renders";
import { installRouter } from "./router";
import { installTree } from "./tree";
import { installA11y } from "./a11y";
import { installLayout } from "./layout";
import { installMotion } from "./motion";
import { installClipboard } from "./clipboard";
import { installConditions } from "./conditions";
import { installPerf } from "./perf";
import { installStorage } from "./storage";
import { installState } from "./state";
import { installStyle } from "./style";
import { findModule, installMirror } from "./mirror";
import { installTesting } from "./testing";
import { installOverlays } from "./overlays";

declare const globalThis: any;

const BUILD = typeof __DOCKSIDE_BUILD__ === "string" ? __DOCKSIDE_BUILD__ : "dev";

/**
 * Installs the runtime once per JS context; evaluating the same build again is a no-op, while a
 * different build (e.g. after a plugin update) replaces the installed one.
 */
function install(): Runtime {
  const existing = globalThis[GLOBAL] as Runtime | undefined;
  if (existing && existing.build === BUILD) return existing;
  const runtime = createRuntime(globalThis);
  runtime.build = BUILD;
  globalThis[GLOBAL] = runtime;

  runtime.register("ping", () => "pong");
  // Clears React Native's error and warning overlays (LogBox): a screen that throws leaves its red
  // overlay over every screen after it. False when LogBox is not loaded.
  runtime.register("dismissErrorOverlays", () => {
    const logBox = findModule(globalThis, (name) => name?.endsWith("Libraries/LogBox/LogBox.js") === true);
    if (typeof logBox?.clearAllLogs !== "function") return false;
    logBox.clearAllLogs();
    return true;
  });
  installInspector(runtime, globalThis);
  installPresentations(runtime, globalThis);
  installNetwork(runtime, globalThis);
  // JavaScript requests are always captured here; the DevTools Network domain is not enabled in
  // every React Native build, and covers only what JavaScript cannot see (images, native loads).
  installNetworkInterception(runtime, globalThis);
  installRenders(runtime, globalThis);
  installRouter(runtime, globalThis);
  installTree(runtime, globalThis);
  installA11y(runtime, globalThis);
  installLayout(runtime, globalThis);
  installMotion(runtime, globalThis);
  installConditions(runtime, globalThis);
  installPerf(runtime, globalThis);
  installStorage(runtime, globalThis);
  installState(runtime, globalThis);
  installStyle(runtime, globalThis);
  installTesting(runtime, globalThis);
  installMirror(runtime, globalThis);
  installOverlays(runtime, globalThis);
  installClipboard(runtime, globalThis);

  runtime.send("ready", {
    hermes: typeof globalThis.HermesInternal !== "undefined",
    devtoolsHook: typeof globalThis.__REACT_DEVTOOLS_GLOBAL_HOOK__ !== "undefined",
  });
  return runtime;
}

try {
  install();
} catch (e) {
  // Never break the app.
}
