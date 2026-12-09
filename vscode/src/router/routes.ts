// What the route picker offers (docs/vscode/run-debug/router.md, "VS Code surface"): the known routes, the current one
// marked, and what was typed when it is not one of them (a path, a deep link or route names).

export interface RouteChoice {
  label: string;
  description?: string;
  /** What `router.open` receives. */
  target: string;
}

export function routeChoices(routes: readonly string[], typed: string, current?: string): RouteChoice[] {
  const text = typed.trim();
  const known = routes.map((r) => ({ label: r, description: r === current ? 'current' : undefined, target: r }));
  if (!text || routes.includes(text)) return known;
  return [{ label: text, description: describeTarget(text), target: text }, ...known];
}

/** How a typed target is opened, in the words the picker shows. */
export function describeTarget(text: string): string {
  if (text.includes('://')) return 'Open as a deep link';
  if (text.startsWith('/')) return 'Open this path';
  return 'Navigate to these route names';
}
