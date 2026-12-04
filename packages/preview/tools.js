/**
 * Commands and panels an app gives the Dockside IDE plugin: a command is a function the IDE (or an
 * AI agent, through Dockside's MCP tools) runs in the app, with typed arguments; a panel is data
 * the IDE shows and reads again on demand. Both are no-ops in release builds.
 */

const commands = new Map();
const panels = new Map();
/** Answers waiting for the IDE to take them, by ticket. */
const finished = new Map();
let lastTicket = 0;

/** The calling line as a bundle `url:line:column`, for the IDE to map to the source. */
function callSite() {
  const stack = String(new Error().stack || "").split("\n");
  // [0] "Error", [1] callSite, [2] command / panel, [3] the caller.
  for (let i = 3; i < stack.length; i++) {
    const match = /((?:https?|file):\/\/[^\s)]+):(\d+):(\d+)/.exec(stack[i]);
    if (match) return `${match[1]}:${match[2]}:${match[3]}`;
  }
  return null;
}

const TYPES = ["string", "number", "boolean"];

/** `{ email: "string", count: { type: "number", default: 3 } }` as a list the IDE builds a form from. */
function normalizeArgs(spec) {
  if (!spec || typeof spec !== "object") return [];
  return Object.keys(spec).map((name) => {
    const raw = spec[name];
    const entry = typeof raw === "string" ? { type: raw } : raw || {};
    const out = { name, type: TYPES.includes(entry.type) ? entry.type : "string" };
    if (entry.default !== undefined) out.default = entry.default;
    if (typeof entry.description === "string") out.description = entry.description;
    if (Array.isArray(entry.choices)) out.choices = entry.choices.map(String);
    return out;
  });
}

const MAX_TEXT = 400000;

/** A value as JSON text: functions, cycles, Maps, Sets, Dates and errors become something readable. */
function toJson(value) {
  const seen = new WeakSet();
  const text = JSON.stringify(value === undefined ? null : value, (key, v) => {
    if (typeof v === "function") return `ƒ ${v.name || "anonymous"}()`;
    if (typeof v === "bigint" || typeof v === "symbol") return String(v);
    if (typeof v === "number" && !Number.isFinite(v)) return String(v);
    if (v instanceof Error) return { name: v.name, message: v.message };
    if (v instanceof Map) return Object.fromEntries(Array.from(v.entries()).map(([k, x]) => [String(k), x]));
    if (v instanceof Set) return Array.from(v);
    if (v && typeof v === "object") {
      if (seen.has(v)) return "[circular]";
      seen.add(v);
    }
    return v;
  });
  return text.length > MAX_TEXT ? JSON.stringify({ truncated: true, text: text.slice(0, MAX_TEXT) }) : text;
}

function failure(error) {
  return JSON.stringify({ ok: false, error: String((error && error.message) || error) });
}

function install() {
  if (globalThis.__DOCKSIDE_APP__) return;
  globalThis.__DOCKSIDE_APP__ = {
    list() {
      return {
        commands: Array.from(commands.entries()).map(([name, c]) => ({ name, description: c.description, args: c.args, callSite: c.callSite })),
        panels: Array.from(panels.entries()).map(([name, p]) => ({ name, description: p.description, callSite: p.callSite })),
      };
    },
    /** Runs a command; resolves to JSON text: {ok, result} or {ok: false, error}. */
    run(name, args) {
      const entry = commands.get(name);
      if (!entry) return Promise.resolve(failure(`No command "${name}"`));
      try {
        return Promise.resolve(entry.handler(args || {})).then(
          (result) => `{"ok":true,"result":${toJson(result)}}`,
          failure,
        );
      } catch (error) {
        return Promise.resolve(failure(error));
      }
    },
    /**
     * Starts run() or read() and returns a ticket; take(ticket) gives the JSON text once it is
     * done (null before). For the IDE, whose connection can't wait for a promise on every engine.
     */
    start(kind, name, args) {
      const ticket = String(++lastTicket);
      const done = (text) => finished.set(ticket, text);
      (kind === "run" ? this.run(name, args) : this.read(name)).then(done, (e) => done(failure(e)));
      return ticket;
    },
    take(ticket) {
      if (!finished.has(ticket)) return null;
      const text = finished.get(ticket);
      finished.delete(ticket);
      return text;
    },
    /** Reads a panel; resolves to JSON text: {ok, data} or {ok: false, error}. */
    read(name) {
      const entry = panels.get(name);
      if (!entry) return Promise.resolve(failure(`No panel "${name}"`));
      try {
        return Promise.resolve(entry.read()).then((data) => `{"ok":true,"data":${toJson(data)}}`, failure);
      } catch (error) {
        return Promise.resolve(failure(error));
      }
    },
  };
}

function isDev() {
  return typeof __DEV__ === "undefined" || __DEV__;
}

/**
 * Registers a command the IDE can run in the app. Returns a function that removes it (for a
 * useEffect clean-up). Registering the same name again replaces it, so Fast Refresh keeps one.
 */
function command(name, handler, options) {
  if (!isDev() || typeof name !== "string" || typeof handler !== "function") return () => {};
  install();
  const entry = {
    handler,
    description: (options && options.description) || "",
    args: normalizeArgs(options && options.args),
    callSite: callSite(),
  };
  commands.set(name, entry);
  return () => {
    if (commands.get(name) === entry) commands.delete(name);
  };
}

/** Registers data the IDE shows: `read` returns it (or a promise of it) each time the IDE asks. */
function panel(name, read, options) {
  if (!isDev() || typeof name !== "string" || typeof read !== "function") return () => {};
  install();
  const entry = { read, description: (options && options.description) || "", callSite: callSite() };
  panels.set(name, entry);
  return () => {
    if (panels.get(name) === entry) panels.delete(name);
  };
}

module.exports = { command, panel, normalizeArgs, toJson };
