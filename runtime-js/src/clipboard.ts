import type { Runtime } from "./bridge";

/** A native module of React Native itself, in both architectures. */
function nativeModule(global: any, name: string): any {
  return global.nativeModuleProxy?.[name] ?? global.__turboModuleProxy?.(name);
}

/** Whether the app is in front: another app that is open would not be allowed to paste what this one copied. */
function inFront(global: any): Promise<boolean> {
  return new Promise((resolve) => {
    const appState = nativeModule(global, "AppState");
    if (typeof appState?.getCurrentAppState !== "function") return resolve(false);
    appState.getCurrentAppState((s: any) => resolve(s?.app_state === "active"), () => resolve(false));
  });
}

/**
 * Has the app copy [text] itself. iOS lets an app paste its own text; for one from outside it asks the person, and the
 * simulator refuses without asking. False when the app is not in front or has no clipboard module.
 */
export async function copyText(global: any, text: string): Promise<boolean> {
  const clipboard = nativeModule(global, "Clipboard");
  if (typeof clipboard?.setString !== "function" || !(await inFront(global))) return false;
  clipboard.setString(text);
  return true;
}

export function installClipboard(runtime: Runtime, global: any) {
  runtime.register("copyText", (args: { text: string }) => copyText(global, args.text));
}
