"use strict";

/**
 * dockside-preview: register components to be shown in isolation from the IDE.
 *
 *   import { preview } from "dockside-preview";
 *   preview(<PrimaryButton title="Save" />);
 *
 * In development builds the IDE shows a preview by running a dedicated root component on the app's
 * surface (AppRegistry.runApplication), and restores the app by running it again. Release builds
 * ignore preview() calls entirely.
 */

const React = require("react");
const { AppRegistry, View, StyleSheet } = require("react-native");

const previews = new Map();
const listeners = new Set();
let selected = null;
let installed = false;
/** The width the preview is laid out in (null: the screen's), for the preview matrix. */
let frameWidth = null;
/** Props set from the IDE's preview controls, per preview. */
const propOverrides = new Map();

/** The calling line of preview() as a bundle `url:line:column`, for the IDE to symbolicate. */
function callSite() {
  const stack = String(new Error().stack || "").split("\n");
  // [0] "Error", [1] callSite, [2] preview, [3] the caller.
  for (let i = 3; i < stack.length; i++) {
    const match = /((?:https?|file):\/\/[^\s)]+):(\d+):(\d+)/.exec(stack[i]);
    if (match) return `${match[1]}:${match[2]}:${match[3]}`;
  }
  return null;
}

/**
 * Whether [element] only provides context to the one element inside it (a Redux Provider, a
 * NavigationContainer, a theme): a single element child and no prop the form could edit. The props
 * form then edits what it wraps.
 */
function isWrapper(element) {
  const props = element && element.props;
  if (!props || !React.isValidElement(props.children)) return false;
  return Object.keys(props).every((key) => {
    if (key === "children") return true;
    const type = typeof props[key];
    return props[key] !== null && type !== "string" && type !== "number" && type !== "boolean";
  });
}

/** The element whose props the form shows: [element], or the one its wrappers wrap. */
function target(element) {
  let current = element;
  for (let depth = 0; depth < 10 && isWrapper(current); depth++) current = current.props.children;
  return current;
}

/** [element] with [overrides] applied to its target, its wrappers kept. */
function withProps(element, overrides) {
  if (element === target(element)) return React.cloneElement(element, overrides);
  return React.cloneElement(element, null, withProps(element.props.children, overrides));
}

function componentName(element) {
  const type = element && element.type;
  if (!type) return null;
  if (typeof type === "string") return type;
  return type.displayName || type.name || (type.type && (type.type.displayName || type.type.name)) || null;
}

function notify() {
  listeners.forEach((listener) => listener());
}

function PreviewSwitch(props) {
  const [, setVersion] = React.useState(0);
  React.useEffect(() => {
    const listener = () => setVersion((v) => v + 1);
    listeners.add(listener);
    return () => listeners.delete(listener);
  }, []);
  const entry = selected ? previews.get(selected) : null;
  if (!entry) return props.children;
  return React.createElement(
    View,
    { style: styles.container, testID: "dockside-preview" },
    React.createElement(PreviewFrame, { key: selected, entry, width: frameWidth }, entry.render(propOverrides.get(selected))),
  );
}

/**
 * The preview's frame. By default ("fill") the component gets the whole screen, as a screen's content
 * does: its root at the top and full width, and flex: 1 fills the screen. "centered": full width at
 * the component's own height, centred vertically (for a button, a row); a component with no height
 * of its own there (flex: 1, or only absolutely positioned content) gets the whole screen. `width` /
 * `height`: a fixed size, as the app gives the component (flex: 1 fills it).
 */
function PreviewFrame(props) {
  const options = props.entry.options || {};
  const [empty, setEmpty] = React.useState(false);
  const width = props.width || options.width;
  const centered = options.layout === "centered" && !empty;
  const style = [
    options.height != null ? { height: options.height } : centered ? null : { flex: 1 },
    width ? { width, alignSelf: "center" } : null,
  ];
  const onLayout = centered && options.height == null ? (e) => {
    if (e.nativeEvent.layout.height < 1) setEmpty(true);
  } : undefined;
  return React.createElement(View, { style, onLayout, testID: "dockside-preview-frame" }, props.children);
}

const PREVIEW_APP_KEY = "dockside-preview";

/** Renders the selected preview as a root of its own. */
function PreviewRoot() {
  return React.createElement(PreviewSwitch, null, null);
}

/**
 * The running app's root: its surface tag and initial props (found via React DevTools' hook). The
 * most recently mounted root wins: Android recreates the activity, and with it the root, on some
 * configuration changes (font scale), leaving the old surface gone.
 */
function findAppRoot() {
  const hook = globalThis.__REACT_DEVTOOLS_GLOBAL_HOOK__;
  if (!hook || !hook.renderers) return null;
  let found = null;
  for (const id of hook.renderers.keys()) {
    const roots = hook.getFiberRoots ? hook.getFiberRoots(id) : null;
    if (!roots) continue;
    for (const root of roots) {
      if (!root.current || !root.current.child) continue; // unmounted
      const stack = [root.current];
      let visited = 0;
      while (stack.length > 0 && visited++ < 200) {
        const fiber = stack.pop();
        const props = fiber.memoizedProps;
        if (props && props.rootTag != null && "initialProps" in props) {
          found = { rootTag: props.rootTag, initialProps: props.initialProps || {} };
          break;
        }
        if (fiber.sibling) stack.push(fiber.sibling);
        if (fiber.child) stack.push(fiber.child);
      }
    }
  }
  return found;
}

function appKey() {
  const keys = AppRegistry.getAppKeys().filter((key) => key !== PREVIEW_APP_KEY);
  return keys.includes("main") ? "main" : keys[0];
}

let appRoot = null;

function install() {
  if (installed) return;
  installed = true;
  AppRegistry.registerComponent(PREVIEW_APP_KEY, () => PreviewRoot);
  globalThis.__DOCKSIDE_PREVIEW__ = {
    list() {
      return Array.from(previews.entries()).map(([id, entry]) => ({ id, title: entry.title, callSite: entry.callSite }));
    },
    /** Replaces the app's root with the preview (the app's state is restored by re-running it on hide). */
    show(id) {
      if (!previews.has(id)) return false;
      selected = id;
      const current = findAppRoot();
      // A new root (the activity was recreated) runs the app again: the preview must be started on it.
      if (current && (!appRoot || current.rootTag !== appRoot.rootTag)) appRoot = current;
      if (!appRoot) return false;
      if (listeners.size === 0) {
        AppRegistry.runApplication(PREVIEW_APP_KEY, { rootTag: appRoot.rootTag, initialProps: {} });
      } else {
        notify();
      }
      return true;
    },
    hide() {
      selected = null;
      if (appRoot) {
        const root = appRoot;
        appRoot = null;
        AppRegistry.runApplication(appKey(), { rootTag: root.rootTag, initialProps: root.initialProps });
      }
      return true;
    },
    get selected() {
      return selected;
    },
    /** Lays the preview out in [width] points (null: the screen's width). */
    setFrame(width) {
      frameWidth = typeof width === "number" && width > 0 ? width : null;
      notify();
      return true;
    },
    /** The preview element's props, as the IDE's controls show them (functions and elements described). */
    props(id) {
      const entry = previews.get(id);
      if (!entry) return null;
      const element = entry.element && target(entry.element);
      const base = element && element.props ? element.props : {};
      const merged = Object.assign({}, base, propOverrides.get(id) || {});
      const out = {};
      for (const key of Object.keys(merged)) {
        if (key === "children" && typeof merged[key] !== "string") continue;
        const value = merged[key];
        const type = value === null ? "null" : Array.isArray(value) ? "array" : typeof value;
        if (type === "function") out[key] = { type, editable: false, value: "ƒ " + (value.name || "anonymous") };
        else if (type === "object" && value && value.$$typeof) out[key] = { type: "element", editable: false, value: "<element>" };
        else out[key] = { type, editable: true, value: type === "object" || type === "array" ? JSON.stringify(value) : value };
      }
      return out;
    },
    /** The component the props form edits (the one wrappers such as a Redux Provider wrap). */
    component(id) {
      const entry = previews.get(id);
      return entry ? componentName(entry.element ? target(entry.element) : entry.component) : null;
    },
    /** Sets props of the preview (merged over the element's own; null removes the IDE's value). */
    setProps(id, values) {
      if (!previews.has(id)) return false;
      const next = Object.assign({}, propOverrides.get(id) || {});
      for (const key of Object.keys(values || {})) {
        if (values[key] === null) delete next[key];
        else next[key] = values[key];
      }
      propOverrides.set(id, next);
      if (selected === id) notify();
      return true;
    },
  };
}

function preview(element, options) {
  if (typeof __DEV__ !== "undefined" && !__DEV__) return;
  install();
  const site = callSite();
  const id = (options && options.id) || site || `preview-${previews.size + 1}`;
  const Wrapper = options && options.wrapper;
  const wrap = (node) => (Wrapper ? React.createElement(Wrapper, null, node) : node);
  const isComponent = typeof element === "function" || (element && !React.isValidElement(element) && typeof element === "object");
  previews.set(id, {
    title: (options && options.title) || componentName(isComponent ? { type: element } : target(element)) || "Preview",
    callSite: site,
    options: { layout: options && options.layout, width: options && options.width, height: options && options.height },
    element: isComponent ? null : element,
    component: isComponent ? { type: element } : null,
    render: (overrides) => {
      if (isComponent) return wrap(React.createElement(element, overrides || null));
      return wrap(overrides && Object.keys(overrides).length > 0 ? withProps(element, overrides) : element);
    },
  });
  if (selected === id) notify();
}

const styles = StyleSheet.create({
  container: { flex: 1, justifyContent: "center", backgroundColor: "white" },
});

const { command, panel } = require("./tools");

module.exports = { preview, command, panel };
