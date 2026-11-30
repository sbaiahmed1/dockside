import type { Runtime } from "./bridge";
import { metroModules } from "./conditions";

/**
 * The app's storage, read and edited through the app's own modules (development builds): Async
 * Storage, MMKV, SecureStore and SQLite (expo-sqlite).
 */

/** The first exports object, among the modules whose path matches, that has all of [names]. */
function findApi(global: any, path: RegExp, names: string[]): any | null {
  for (const exports of metroModules(global, path)) {
    for (const candidate of [exports, exports?.default]) {
      if (candidate && names.every((n) => typeof candidate[n] === "function")) return candidate;
    }
  }
  return null;
}

const MAX_VALUE = 4000;
const clip = (v: string | null | undefined): string | null => (v == null ? null : v.length > MAX_VALUE ? `${v.slice(0, MAX_VALUE)}…` : v);

export interface Entry {
  key: string;
  value: string | null;
  type?: string;
}

/** Keys the app used with SecureStore (it has no way to list them), and MMKV stores it created. */
const secureKeys = new Set<string>();
const mmkvIds = new Set<string>();
const sqliteNames = new Set<string>();

function asyncStorage(global: any) {
  return findApi(global, /@react-native-async-storage\/async-storage\//, ["getAllKeys", "multiGet", "setItem", "removeItem"]);
}

function mmkvModule(global: any) {
  return findApi(global, /react-native-mmkv\/(src|lib)\/(index|createMMKV\/createMMKV)/, ["createMMKV"]);
}

function secureStore(global: any) {
  return findApi(global, /expo-secure-store\//, ["getItemAsync", "setItemAsync", "deleteItemAsync"]);
}

function sqlite(global: any) {
  return findApi(global, /expo-sqlite\/(src|build)\/(index|SQLiteDatabase)/, ["openDatabaseSync"]);
}

/** Wraps the libraries' functions once, to learn the SecureStore keys, MMKV stores and databases the app uses. */
export function followStorage(global: any) {
  if (global.__DOCKSIDE_STORAGE_FOLLOWED__) return;
  const wrap = (api: any, name: string, record: (args: any[]) => void) => {
    const original = api?.[name];
    if (typeof original !== "function" || original.__dockside) return;
    const wrapped = function (this: any, ...args: any[]) {
      try {
        record(args);
      } catch {
        // never interfere with the app
      }
      return original.apply(this, args);
    };
    (wrapped as any).__dockside = true;
    try {
      api[name] = wrapped;
    } catch {
      // read-only export
    }
  };
  const secure = secureStore(global);
  for (const name of ["getItemAsync", "setItemAsync", "deleteItemAsync", "getItem", "setItem"]) {
    wrap(secure, name, (args) => typeof args[0] === "string" && secureKeys.add(args[0]));
  }
  wrap(mmkvModule(global), "createMMKV", (args) => typeof args[0]?.id === "string" && mmkvIds.add(args[0].id));
  const db = sqlite(global);
  for (const name of ["openDatabaseSync", "openDatabaseAsync"]) wrap(db, name, (args) => typeof args[0] === "string" && sqliteNames.add(args[0]));
  global.__DOCKSIDE_STORAGE_FOLLOWED__ = !!(secure || db || mmkvModule(global));
}

/** MMKV values carry no type: a string when it reads as one, else a number or a boolean. */
function mmkvValue(store: any, key: string): Entry {
  const asString = store.getString?.(key);
  // A number reads as an empty or unprintable string: only a printable, non-empty string is one.
  if (typeof asString === "string" && asString !== "" && !/[\u0000-\u0008]/.test(asString)) return { key, value: clip(asString), type: "string" };
  const asNumber = store.getNumber?.(key);
  if (typeof asNumber === "number" && Number.isFinite(asNumber) && asNumber !== 0) return { key, value: String(asNumber), type: "number" };
  const asBoolean = store.getBoolean?.(key);
  if (typeof asBoolean === "boolean") return { key, value: String(asBoolean), type: "boolean" };
  return { key, value: asNumber !== undefined ? String(asNumber) : null, type: "other" };
}

function mmkvStore(global: any, id: string | undefined) {
  const mod = mmkvModule(global);
  if (!mod) return null;
  return id && id !== "mmkv.default" ? mod.createMMKV({ id }) : mod.createMMKV();
}

async function sqliteDatabases(global: any): Promise<string[]> {
  const names = new Set(sqliteNames);
  const db = sqlite(global);
  const dir = db?.defaultDatabaseDirectory;
  const fs = metroModules(global, /expo-file-system\/(src|build)\/index\.(ts|js)$/)[0];
  try {
    const Directory = fs?.Directory;
    if (typeof dir === "string" && typeof Directory === "function") {
      const listing = new Directory(dir.startsWith("file://") ? dir : `file://${dir}`).list();
      for (const item of listing) if (typeof item?.name === "string" && /\.(db|sqlite|sqlite3)$/.test(item.name)) names.add(item.name);
    }
  } catch {
    // no such folder yet
  }
  return [...names].sort();
}

export async function storageList(global: any, extra: { mmkvIds?: string[] } = {}) {
  followStorage(global);
  for (const id of extra.mmkvIds ?? []) mmkvIds.add(id);
  const out: any = {};
  const async = asyncStorage(global);
  if (async) {
    const keys: string[] = [...(await async.getAllKeys())].sort();
    const pairs: [string, string | null][] = keys.length > 0 ? await async.multiGet(keys.slice(0, 500)) : [];
    out.asyncStorage = pairs.map(([key, value]) => ({ key, value: clip(value) }));
  }
  const mod = mmkvModule(global);
  if (mod) {
    const ids = ["mmkv.default", ...[...mmkvIds].filter((i) => i !== "mmkv.default")];
    out.mmkv = ids.map((id) => {
      const store = mmkvStore(global, id);
      const keys: string[] = store ? [...store.getAllKeys()].sort() : [];
      return { id, entries: keys.slice(0, 500).map((k) => mmkvValue(store, k)) };
    });
  }
  const secure = secureStore(global);
  if (secure) {
    const entries: Entry[] = [];
    for (const key of [...secureKeys].sort()) entries.push({ key, value: clip(await secure.getItemAsync(key)) });
    out.secureStore = entries;
  }
  const db = sqlite(global);
  if (db) {
    out.sqlite = await sqliteDatabases(global);
    // The folder, for the plugin to list (the app may not include expo-file-system).
    out.sqliteDir = typeof db.defaultDatabaseDirectory === "string" ? db.defaultDatabaseDirectory.replace(/^file:\/\//, "") : null;
  }
  return out;
}

export async function storageSet(global: any, args: { kind: string; id?: string; key: string; value: string | null }) {
  switch (args.kind) {
    case "asyncStorage": {
      const api = asyncStorage(global);
      if (args.value === null) await api.removeItem(args.key);
      else await api.setItem(args.key, args.value);
      return true;
    }
    case "mmkv": {
      const store = mmkvStore(global, args.id);
      if (args.value === null) store.remove(args.key);
      else {
        // Keep numbers and booleans typed when the current value is.
        const current = mmkvValue(store, args.key).type;
        if (current === "number" && args.value.trim() !== "" && !Number.isNaN(Number(args.value))) store.set(args.key, Number(args.value));
        else if (current === "boolean" && (args.value === "true" || args.value === "false")) store.set(args.key, args.value === "true");
        else store.set(args.key, args.value);
      }
      return true;
    }
    case "secureStore": {
      const api = secureStore(global);
      secureKeys.add(args.key);
      if (args.value === null) await api.deleteItemAsync(args.key);
      else await api.setItemAsync(args.key, args.value);
      return true;
    }
    default:
      throw new Error(`Unknown storage: ${args.kind}`);
  }
}

/** Runs SQL on one of the app's databases: rows for queries, the change count for the rest. */
export function sqliteQuery(global: any, args: { db: string; sql: string }) {
  const api = sqlite(global);
  if (!api) throw new Error("expo-sqlite is not in the app");
  const db = api.openDatabaseSync(args.db);
  const sql = args.sql.trim();
  if (/^(select|pragma|with|explain)\b/i.test(sql)) {
    const rows: any[] = db.getAllSync(sql);
    const columns = rows.length > 0 ? Object.keys(rows[0]) : [];
    return { columns, rows: rows.slice(0, 1000).map((r) => columns.map((c) => (r[c] == null ? null : typeof r[c] === "object" ? "[blob]" : String(r[c])))) };
  }
  const result = db.runSync(sql);
  return { changes: result?.changes ?? 0 };
}

export function installStorage(runtime: Runtime, global: any) {
  try {
    followStorage(global);
  } catch {
    // modules not loaded yet
  }
  runtime.register("storageList", (args: { mmkvIds?: string[] } | null) => storageList(global, args ?? {}));
  runtime.register("storageSet", (args: any) => storageSet(global, args));
  runtime.register("sqliteQuery", (args: any) => sqliteQuery(global, args));
  runtime.register("secureStoreKey", (args: { key: string }) => {
    secureKeys.add(args.key);
    return true;
  });
}
