import { flattenStyle } from "./a11y";
import type { Runtime } from "./bridge";
import { type Fiber, fiberRoots, renderers } from "./fiber";

/**
 * Conditions the full audit puts the app in that no device setting gives: the right-to-left layout
 * and the WCAG 1.4.12 text spacing. Both reach React Native through Metro's module registry
 * (development builds).
 */

/** The exports of the first module whose path matches, through Metro's registry. */
export function metroModules(global: any, path: RegExp): any[] {
  const metro = global.__r;
  const modules = typeof metro?.getModules === "function" ? metro.getModules() : null;
  const out: any[] = [];
  if (!modules) return out;
  modules.forEach((m: any, id: number) => {
    if (!path.test(m?.verboseName ?? "")) return;
    try {
      const exports = m.isInitialized ? m.publicModule?.exports : metro(id);
      if (exports) out.push(exports);
    } catch {
      // not loadable
    }
  });
  return out;
}

/**
 * Forces the right-to-left layout on or off. React Native stores it in the app's preferences and
 * applies it when the app starts: the plugin restarts the app afterwards.
 */
export function setDirection(global: any, rtl: boolean): { ok: boolean; isRTL: boolean | null } {
  const exports = metroModules(global, /Libraries\/ReactNative\/I18nManager\.js$/)[0];
  const i18n = exports?.default ?? exports;
  if (!i18n || typeof i18n.forceRTL !== "function") return { ok: false, isRTL: null };
  if (rtl) i18n.allowRTL?.(true);
  i18n.forceRTL(rtl);
  return { ok: true, isRTL: typeof i18n.getConstants === "function" ? !!i18n.getConstants().isRTL : !!i18n.isRTL };
}

/** The spacing WCAG 1.4.12 asks text to survive: line height 1.5×, letter spacing 0.12× the font size. */
export function spacingFor(style: any): { lineHeight: number; letterSpacing: number } {
  const flat = flattenStyle(style);
  const size = typeof flat.fontSize === "number" ? flat.fontSize : 14;
  const line = typeof flat.lineHeight === "number" ? flat.lineHeight : 0;
  const letters = typeof flat.letterSpacing === "number" ? flat.letterSpacing : 0;
  return { lineHeight: Math.max(line, size * 1.5), letterSpacing: Math.max(letters, size * 0.12) };
}

const COMPOSITE = new Set([0, 1, 11, 14, 15]);

/**
 * Re-renders every component, so elements are created again (with the text spacing on or off).
 * Uses the React DevTools renderer interface (development builds).
 */
export function rerenderAll(global: any): number {
  let scheduled = 0;
  const all = renderers(global).filter((r) => typeof r?.scheduleUpdate === "function");
  if (all.length === 0) return 0;
  for (const root of fiberRoots(global)) {
    const stack: Fiber[] = root.current?.child ? [root.current.child] : [];
    while (stack.length > 0 && scheduled < 20000) {
      const f = stack.pop()!;
      if (COMPOSITE.has(f.tag)) {
        for (const r of all) {
          try {
            r.scheduleUpdate(f);
            scheduled++;
            break;
          } catch {
            // another renderer's fiber
          }
        }
      }
      if (f.sibling) stack.push(f.sibling);
      if (f.child) stack.push(f.child);
    }
  }
  return scheduled;
}

const PATCHED = "__docksideTextSpacing";

/**
 * A JSX factory that adds the text spacing to Text while it is on. Made by a function of its own:
 * Hermes gives loop variables one binding for all iterations, so closures made in a loop share it.
 */
function spacingWrapper(global: any, original: (...args: any[]) => any) {
  const wrapped = function (this: any, type: any, props: any, ...rest: any[]) {
    // Text is read on each call: a newer runtime (plugin update) can correct it without re-wrapping.
    if (global.__DOCKSIDE_TEXT_SPACING__ && type === global.__DOCKSIDE_SPACING_TEXT__ && props && typeof props === "object") {
      props = { ...props, style: [props.style, spacingFor(props.style)] };
    }
    return original.call(this, type, props, ...rest);
  };
  (wrapped as any)[PATCHED] = true;
  return wrapped;
}

/**
 * Adds the WCAG text spacing to every `<Text>` created from now on (wrapping the JSX runtime and
 * React.createElement), or takes it away; then re-renders everything. Returns how many components
 * were re-rendered (0: nothing could be patched).
 */
export function setTextSpacing(global: any, on: boolean): { patched: number; rerendered: number } {
  // The Text apps import from react-native (its index); Text.js's default export is another function.
  const index = metroModules(global, /node_modules\/react-native\/index\.js$/)[0];
  const textExports = metroModules(global, /Libraries\/Text\/Text\.js$/)[0];
  const Text = index?.Text ?? textExports?.default ?? textExports;
  if (!Text) return { patched: 0, rerendered: 0 };
  global.__DOCKSIDE_TEXT_SPACING__ = on;
  global.__DOCKSIDE_SPACING_TEXT__ = Text;
  let patched = 0;
  const targets: Array<[any, string]> = [];
  for (const m of metroModules(global, /react\/(cjs\/react-jsx-(dev-)?runtime\.(development|production)\.js|jsx-(dev-)?runtime\.js)$/)) {
    for (const key of ["jsx", "jsxs", "jsxDEV"]) if (typeof m[key] === "function") targets.push([m, key]);
  }
  for (const m of metroModules(global, /react\/(index\.js|cjs\/react\.(development|production)\.js)$/)) {
    if (typeof m.createElement === "function") targets.push([m, "createElement"]);
  }
  const seen = new Set<string>();
  const ids = new Map<any, number>();
  for (const [m, key] of targets) {
    // The same exports are reached through two paths (jsx-runtime.js re-exports its cjs file).
    if (!ids.has(m)) ids.set(m, ids.size);
    const id = `${ids.get(m)}:${key}`;
    if (seen.has(id)) continue;
    seen.add(id);
    const current = m[key];
    if (current[PATCHED]) {
      patched++;
      continue;
    }
    try {
      m[key] = spacingWrapper(global, current);
      patched++;
    } catch {
      // read-only export
    }
  }
  // Texts on screen now: their elements may be cached (React Compiler) or made by code that keeps
  // its own reference to the JSX factory, so their props are set on the fibers themselves.
  const overridden = overrideTextStyles(global, Text, on);
  return { patched, rerendered: overridden + (patched > 0 ? rerenderAll(global) : 0) };
}

/** Each mounted Text's style before the spacing was added, to put back. */
const originalStyles = new WeakMap<object, unknown>();

/**
 * Adds the spacing to the style of every mounted `<Text>` (or puts the style back), through the
 * React DevTools renderer interface's overrideProps (development builds). Returns how many.
 */
export function overrideTextStyles(global: any, Text: any, on: boolean): number {
  const all = renderers(global).filter((r) => typeof r?.overrideProps === "function");
  if (all.length === 0) return 0;
  let count = 0;
  for (const root of fiberRoots(global)) {
    const stack: Fiber[] = root.current?.child ? [root.current.child] : [];
    const texts: Fiber[] = [];
    while (stack.length > 0 && texts.length < 2000) {
      const f = stack.pop()!;
      if (f.type === Text) texts.push(f);
      if (f.sibling) stack.push(f.sibling);
      if (f.child) stack.push(f.child);
    }
    for (const f of texts) {
      const key = originalStyles.has(f) || !(f as any).alternate ? f : originalStyles.has((f as any).alternate) ? (f as any).alternate : f;
      let style: unknown;
      if (on) {
        const current = f.memoizedProps?.style;
        if (!originalStyles.has(key)) originalStyles.set(key, current);
        style = [originalStyles.get(key), spacingFor(originalStyles.get(key))];
      } else {
        if (!originalStyles.has(key)) continue;
        style = originalStyles.get(key);
        originalStyles.delete(key);
      }
      for (const r of all) {
        try {
          r.overrideProps(f, ["style"], style);
          count++;
          break;
        } catch {
          // another renderer's fiber
        }
      }
    }
  }
  return count;
}

export function installConditions(runtime: Runtime, global: any) {
  runtime.register("setDirection", (args: { rtl?: boolean }) => setDirection(global, !!args?.rtl));
  runtime.register("setTextSpacing", (args: { on?: boolean }) => setTextSpacing(global, !!args?.on));
  runtime.register("archInfo", () => archInfo(global));
  runtime.register("setPseudoLocalization", (args: { on?: boolean }) => setPseudoLocalization(global, !!args?.on));
}

// ---- Pseudo-localization ----

const ACCENTS: Record<string, string> = {
  a: "å", b: "ƀ", c: "ç", d: "ð", e: "é", f: "ƒ", g: "ĝ", h: "ĥ", i: "î", j: "ĵ", k: "ķ", l: "ļ", m: "ɱ", n: "ñ", o: "ö", p: "þ", q: "ǫ", r: "ŕ", s: "š", t: "ţ", u: "û", v: "ṽ", w: "ŵ", x: "ẋ", y: "ý", z: "ž",
  A: "Å", B: "Ɓ", C: "Ç", D: "Ð", E: "É", F: "Ƒ", G: "Ĝ", H: "Ĥ", I: "Î", J: "Ĵ", K: "Ķ", L: "Ļ", M: "Ṁ", N: "Ñ", O: "Ö", P: "Þ", Q: "Ǫ", R: "Ŕ", S: "Š", T: "Ţ", U: "Û", V: "Ṽ", W: "Ŵ", X: "Ẋ", Y: "Ý", Z: "Ž",
};

/** "Save" → "[Šåvé·]": accented (to spot hard-coded text) and 40% longer (as German or French often is). */
export function pseudo(text: string): string {
  if (!/[A-Za-z]/.test(text)) return text;
  const accented = text.replace(/[A-Za-z]/g, (c) => ACCENTS[c] ?? c);
  const extra = Math.max(1, Math.round(text.trim().length * 0.4) - 2);
  return `[${accented}${"·".repeat(extra)}]`;
}

const pseudoOriginals = new WeakMap<object, unknown>();

/** Every mounted Text's string children made pseudo (or put back), through overrideProps. */
export function setPseudoLocalization(global: any, on: boolean): number {
  const index = metroModules(global, /node_modules\/react-native\/index\.js$/)[0];
  const Text = index?.Text;
  const all = renderers(global).filter((r) => typeof r?.overrideProps === "function");
  if (!Text || all.length === 0) return 0;
  let count = 0;
  const convert = (children: unknown): unknown =>
    typeof children === "string" ? pseudo(children) : Array.isArray(children) ? children.map((c) => (typeof c === "string" ? pseudo(c) : c)) : children;
  for (const root of fiberRoots(global)) {
    const stack: Fiber[] = root.current?.child ? [root.current.child] : [];
    const texts: Fiber[] = [];
    while (stack.length > 0) {
      const f = stack.pop()!;
      if (f.type === Text) texts.push(f);
      if (f.sibling) stack.push(f.sibling);
      if (f.child) stack.push(f.child);
    }
    for (const f of texts) {
      const alt = (f as any).alternate;
      const key = pseudoOriginals.has(f) ? f : alt && pseudoOriginals.has(alt) ? alt : f;
      let children: unknown;
      if (on) {
        if (pseudoOriginals.has(key)) continue;
        pseudoOriginals.set(key, f.memoizedProps?.children);
        children = convert(f.memoizedProps?.children);
      } else {
        if (!pseudoOriginals.has(key)) continue;
        children = pseudoOriginals.get(key);
        pseudoOriginals.delete(key);
      }
      for (const r of all) {
        try {
          r.overrideProps(f, ["children"], children);
          count++;
          break;
        } catch {
          // another renderer's fiber
        }
      }
    }
  }
  return count;
}

// ---- Architecture ----

/** What the running app uses: Fabric, TurboModules, bridgeless mode, and React Native's version. */
export function archInfo(global: any) {
  const version = metroModules(global, /node_modules\/react-native\/Libraries\/Core\/ReactNativeVersion\.js$/)[0]?.version;
  return {
    fabric: global.nativeFabricUIManager != null,
    turboModules: global.__turboModuleProxy != null || global.RN$Bridgeless === true,
    bridgeless: global.RN$Bridgeless === true,
    reactNative: version ? `${version.major}.${version.minor}.${version.patch}${version.prerelease ? "-" + version.prerelease : ""}` : null,
  };
}
