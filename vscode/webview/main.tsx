import '@vscode/codicons/dist/codicon.css';
import { useEffect, useRef, useState } from 'react';
import { createRoot } from 'react-dom/client';
import { announceReady, command, config, pageState, savePageState } from './bus';
import { DeviceView } from './device/DeviceView';
import { ToolTabs } from './ToolTabs';
import './styles.css';

function Blocked({ reason }: { reason: string }) {
  return (
    <div className="placeholder">
      <p>{reason}</p>
      {/daemon/i.test(reason) && <button onClick={() => command('dockside.showDaemonLog')}>Show Log</button>}
    </div>
  );
}

/** Below this width the tools go under the device, as in a narrow side bar. */
const SIDE_BY_SIDE_MIN = 640;

/**
 * The device and the tools with a divider between them: side by side when the panel is wide (the plugin's 42 %
 * split), the device above the tools when it is narrow. Each layout keeps its own divider position.
 */
function Split() {
  const root = useRef<HTMLDivElement>(null);
  const [wide, setWide] = useState(true);
  const [split, setSplit] = useState(() => pageState().split ?? 0.42);
  const [splitDown, setSplitDown] = useState(() => pageState().splitDown ?? 0.55);
  useEffect(() => {
    const el = root.current!;
    const observer = new ResizeObserver(() => setWide(el.clientWidth >= SIDE_BY_SIDE_MIN));
    observer.observe(el);
    return () => observer.disconnect();
  }, []);
  const fraction = wide ? split : splitDown;
  const set = wide ? setSplit : setSplitDown;
  const key = wide ? 'split' : 'splitDown';
  const reset = wide ? 0.42 : 0.55;
  const onDown = (e: React.PointerEvent<HTMLDivElement>) => {
    const bar = e.currentTarget;
    bar.setPointerCapture(e.pointerId);
    let last = fraction;
    const move = (m: PointerEvent) => {
      const r = root.current!.getBoundingClientRect();
      last = Math.min(0.8, Math.max(0.2, wide ? (m.clientX - r.left) / r.width : (m.clientY - r.top) / r.height));
      set(last);
    };
    const up = () => {
      bar.removeEventListener('pointermove', move);
      bar.removeEventListener('pointerup', up);
      savePageState({ [key]: last });
    };
    bar.addEventListener('pointermove', move);
    bar.addEventListener('pointerup', up);
  };
  const size = wide ? { width: `${fraction * 100}%` } : { height: `${fraction * 100}%` };
  return (
    <div className={wide ? 'split' : 'split split-down'} ref={root}>
      <div className="split-device" style={size}><DeviceView /></div>
      <div className="split-divider" role="separator" aria-orientation={wide ? 'vertical' : 'horizontal'} onPointerDown={onDown}
        onDoubleClick={() => { set(reset); savePageState({ [key]: reset }); }} />
      <div className="split-tools"><ToolTabs /></div>
    </div>
  );
}

function App() {
  return config.blocked ? <Blocked reason={config.blocked} /> : <Split />;
}

createRoot(document.getElementById('root')!).render(<App />);
announceReady();
