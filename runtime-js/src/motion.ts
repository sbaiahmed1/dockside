import { type A11yIssue, audit, type Platform, ownership } from "./a11y";
import type { Runtime } from "./bridge";
import { displayName, type Fiber, firstHostFiber, hostBox } from "./fiber";
import { measureRoot, rootHostInstance, viewDataAt } from "./inspector";
import { idOf } from "./tree";

type AnyFiber = Fiber & { tag: number; memoizedProps?: any };

/** A screen region that kept changing, as fractions of the screen, and for how long (seconds). */
export interface MovingRegion {
  x: number;
  y: number;
  width: number;
  height: number;
  /** For moving regions, when it was last seen moving (s); for flashing ones, flashes per second. */
  seconds: number;
  /**
   * moving: still moving after 5 s (WCAG 2.2.2). flashing: more than three flashes a second
   * (WCAG 2.3.1). reduce-motion: still moving with Reduce Motion on.
   */
  kind?: "moving" | "flashing" | "reduce-motion";
}

const PAUSE_WORDS = /pause|stop|hide|mute|arr[êe]ter|masquer|pausa|anhalten/i;

/** What a region that moves on its own is, and whether people can pause it. */
export async function motionIssues(global: any, regions: MovingRegion[], platform: Platform): Promise<A11yIssue[]> {
  const root = rootHostInstance(global);
  const size = root ? await measureRoot(root) : null;
  if (!root || !size || size.width === 0) return [];
  // A visible pause, stop or hide control on the screen is a way to stop it (checked manually).
  const controls = audit(global, { minTarget: 44, platform }).focus.filter((s) => s.interactive && PAUSE_WORDS.test(`${s.label} ${s.hint}`));
  const issues: A11yIssue[] = [];
  const seen = new Set<number>();
  for (const region of regions) {
    // A region can join neighbours (a banner next to a video): hit-test points across it and judge
    // each component found on its own.
    const columns = Math.min(4, Math.max(1, Math.round(region.width * 24)));
    const rows = Math.min(4, Math.max(1, Math.round(region.height * 48)));
    const movers = new Map<number, AnyFiber | null>();
    for (let i = 0; i < columns; i++) {
      for (let j = 0; j < rows; j++) {
        const x = region.x + ((i + 0.5) / columns) * region.width;
        const y = region.y + ((j + 0.5) / rows) * region.height;
        const data = await viewDataAt(global, root, x * size.width, y * size.height);
        const closest: AnyFiber | null = data?.closestInstance ?? null;
        const id = closest ? idOf(closest as any) : -1;
        if (!movers.has(id)) movers.set(id, closest);
      }
    }
    // A container hit where its moving child is not at that moment (the track of a sliding bar) is
    // not what moves: keep the innermost of nested hits.
    const hits = [...movers.values()].filter((f): f is AnyFiber => f != null);
    for (const [id, f] of [...movers]) {
      if (f && hits.some((other) => other !== f && isAncestor(f, other))) movers.delete(id);
    }
    const kind = region.kind ?? "moving";
    for (const [id, mover] of movers) {
      let pausable = false;
      let video = false;
      let essential = false;
      for (let f: AnyFiber | null = mover; f; f = f.return as AnyFiber | null) {
        const name = displayName(f);
        // Video with its native controls can be paused; a progress spinner is essential.
        if (/^(VideoView|Video|ReactVideo)$/.test(name)) {
          video = true;
          if (f.memoizedProps?.nativeControls !== false && f.memoizedProps?.controls !== false) pausable = true;
        }
        if (/ActivityIndicator|ProgressBar/.test(name)) essential = true;
      }
      // Flashing has no exception: a pausable video that flashes still fails. Reduce Motion is about
      // animations: video and progress indicators keep playing by design.
      if (kind === "moving" && (pausable || essential)) continue;
      if (kind === "reduce-motion" && (video || essential)) continue;
      if (seen.has(id)) continue;
      seen.add(id);
      const { owners, site } = mover ? ownership(mover) : { owners: [], site: {} };
      const regionFrame = { x: region.x * size.width, y: region.y * size.height, width: region.width * size.width, height: region.height * size.height };
      const host = mover && mover.tag !== 5 ? (firstHostFiber(mover as any) as AnyFiber | null) : mover;
      const box = host ? hostBox(global, host) : null;
      const where = { id: mover ? id : 0, owners, element: mover ? displayName(mover) : "Screen region", frame: box ?? regionFrame, site };
      if (kind === "flashing") {
        issues.push({
          rule: "flashing", severity: "error", ...where,
          message: `Flashes about ${Math.round(region.seconds)} times a second over a large area. More than three flashes in any second can trigger seizures: slow it to three or fewer, shrink it, or lower its contrast.`,
        });
      } else if (kind === "reduce-motion") {
        issues.push({
          rule: "reduce-motion", severity: "warning", ...where,
          message: `Still animates with Reduce Motion on. Check AccessibilityInfo.isReduceMotionEnabled() (or Reanimated's useReducedMotion / ReduceMotion.System) and replace the motion with a fade or a still state.`,
        });
      } else {
        issues.push({
          rule: "moving-content",
          severity: controls.length > 0 ? "info" : "warning",
          ...where,
          message: controls.length > 0
            ? `Keeps moving for more than ${Math.floor(region.seconds)} s. Check that "${controls[0].label}" pauses, stops or hides it.`
            : `Moves on its own for more than 5 s (still moving after ${Math.floor(region.seconds)} s) with no way to pause, stop or hide it. Stop it within 5 s, or add a pause control (and respect the system's Reduce Motion setting).`,
        });
      }
    }
  }
  return issues;
}

function isAncestor(ancestor: AnyFiber, fiber: AnyFiber): boolean {
  for (let f = fiber.return as AnyFiber | null; f; f = f.return as AnyFiber | null) {
    if (f === ancestor || f === (ancestor as any).alternate) return true;
  }
  return false;
}

export function installMotion(runtime: Runtime, global: any) {
  runtime.register("motionIssues", async (args: { regions: MovingRegion[]; platform?: Platform }) => {
    const root = rootHostInstance(global);
    const size = root ? await measureRoot(root) : null;
    return { root: size, issues: await motionIssues(global, args?.regions ?? [], args?.platform === "android" ? "android" : "ios") };
  });
}
