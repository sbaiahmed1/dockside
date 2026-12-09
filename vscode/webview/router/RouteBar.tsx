// The URL bar above the device screen (docs/vscode/run-debug/router.md): the app's current route, the known routes
// to pick from, Back and Home. The webview counterpart of DevicePanel.createUrlBar.
import { useEffect, useRef, useState } from 'react';
import type { Route } from '../../src/protocol/generated';
import { on, request } from '../bus';
import { ToolbarButton } from '../Toolbar';

export function RouteBar() {
  const [current, setCurrent] = useState<Route | undefined>();
  const [routes, setRoutes] = useState<string[]>([]);
  const [text, setText] = useState('');
  const input = useRef<HTMLInputElement>(null);

  useEffect(() => {
    const show = (c: Route | undefined, r: string[]) => {
      setCurrent(c);
      setRoutes(r);
      // Not while the developer types in it.
      if (document.activeElement !== input.current) setText(c?.display ?? '');
    };
    void request('router.state', {}).then((s) => show(s.current, s.routes), () => undefined);
    return on('router/changed', (e) => show(e.current, e.routes));
  }, []);

  if (!current && !routes.length) return null;
  const open = (target: string) => {
    if (target.trim()) void request('router.open', { target: target.trim() }).catch(() => undefined);
  };
  return (
    <div className="route-bar toolbar" role="toolbar" aria-label="Route">
      <ToolbarButton icon="arrow-small-left" title="Navigate Back" disabled={!current?.canGoBack} onClick={() => void request('router.back', {}).catch(() => undefined)} />
      <ToolbarButton icon="home" title="Go to the First Route" disabled={!current && !routes.length} onClick={() => open(routes[0] ?? '/')} />
      <input ref={input} className="route-input" list="dockside-routes" value={text} spellCheck={false}
        placeholder={current ? undefined : 'Type a path (e.g. /explore) or a deep link'}
        title="Current route. Type a path (e.g. /explore) or a deep link and press Enter."
        aria-label="Current route"
        onChange={(e) => setText(e.target.value)}
        onKeyDown={(e) => {
          if (e.key === 'Enter') {
            open(text);
            input.current?.blur();
          } else if (e.key === 'Escape') {
            setText(current?.display ?? '');
            input.current?.blur();
          }
        }}
        onBlur={() => setText((t) => (t.trim() ? t : current?.display ?? ''))} />
      <datalist id="dockside-routes">
        {routes.map((r) => <option key={r} value={r} />)}
      </datalist>
    </div>
  );
}
