import { readdirSync, readFileSync, realpathSync } from "node:fs";
import { homedir } from "node:os";
import { join, relative, resolve, isAbsolute } from "node:path";

/** A running Dockside, as it describes itself in `~/.dockside/instances/<pid>.json`. */
export interface Instance {
  pid: number;
  port: number;
  token: string;
  protocol: number;
  version: string;
  ide?: string;
  projects: { name: string; path: string }[];
}

export type Choice = { instance: Instance; project: { name: string; path: string } } | { error: string };

export const NOT_RUNNING =
  "Dockside isn't running. Open your React Native project in WebStorm or VS Code with Dockside installed, then try again.";

/** The editor an instance runs in, for messages: "VS Code", or the IDE's name without its version ("WebStorm"). */
export function editorName(ide: string | undefined): string {
  if (ide === "vscode") return "VS Code";
  return ide?.replace(/\s+\d[\w.]*$/, "").trim() || "the IDE";
}

export function instancesDir(): string {
  return join(homedir(), ".dockside", "instances");
}

/** Whether a process is alive (one of another user's counts: it exists). */
export function alive(pid: number): boolean {
  try {
    process.kill(pid, 0);
    return true;
  } catch (e) {
    return (e as NodeJS.ErrnoException).code === "EPERM";
  }
}

/** The running Dockside instances. A file left by an IDE that crashed is skipped. */
export function readInstances(dir = instancesDir(), isAlive = alive): Instance[] {
  let names: string[];
  try {
    names = readdirSync(dir);
  } catch {
    return [];
  }
  const found: Instance[] = [];
  for (const name of names) {
    if (!name.endsWith(".json") || name.startsWith(".")) continue;
    try {
      const value = JSON.parse(readFileSync(join(dir, name), "utf8"));
      if (typeof value.port !== "number" || typeof value.token !== "string" || typeof value.pid !== "number") continue;
      if (!isAlive(value.pid)) continue;
      found.push({
        pid: value.pid,
        port: value.port,
        token: value.token,
        protocol: typeof value.protocol === "number" ? value.protocol : 0,
        version: String(value.version ?? "unknown"),
        ide: value.ide,
        projects: Array.isArray(value.projects) ? value.projects.filter((p: any) => typeof p?.path === "string") : [],
      });
    } catch {
      // Being written, or not ours.
    }
  }
  return found;
}

function real(path: string): string {
  const absolute = resolve(path);
  try {
    return realpathSync(absolute);
  } catch {
    return absolute;
  }
}

function inside(child: string, parent: string): boolean {
  const r = relative(parent, child);
  return r === "" || (!r.startsWith("..") && !isAbsolute(r));
}

/**
 * The project to work on for an agent started in [wanted]: the open project that folder is in (the
 * innermost), else the only open project inside it, else the only open project at all.
 */
export function choose(instances: Instance[], wanted: string): Choice {
  const all = instances.flatMap((instance) => instance.projects.map((project) => ({ instance, project })));
  if (all.length === 0) return { error: NOT_RUNNING };
  const here = real(wanted);
  const containing = all
    .filter((c) => inside(here, real(c.project.path)))
    .sort((a, b) => real(b.project.path).length - real(a.project.path).length);
  if (containing.length > 0) return containing[0];
  const below = all.filter((c) => inside(real(c.project.path), here));
  if (below.length === 1) return below[0];
  if (all.length === 1) return all[0];
  return {
    error:
      `Several projects are open in Dockside (${all.map((c) => c.project.path).join(", ")}). ` +
      "Start the agent in one of them, or set DOCKSIDE_PROJECT to the one to use.",
  };
}
