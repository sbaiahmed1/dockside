import '@vscode/codicons/dist/codicon.css';
import { useRef, useState } from 'react';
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

/** The device on the left, the tools on the right, with a divider between them (the plugin's 42% split). */
function Split() {
  const [split, setSplit] = useState(() => pageState().split ?? 0.42);
  const root = useRef<HTMLDivElement>(null);
  const onDown = (e: React.PointerEvent<HTMLDivElement>) => {
    const bar = e.currentTarget;
    bar.setPointerCapture(e.pointerId);
    const move = (m: PointerEvent) => {
      const r = root.current!.getBoundingClientRect();
      setSplit(Math.min(0.8, Math.max(0.2, (m.clientX - r.left) / r.width)));
    };
    const up = () => {
      bar.removeEventListener('pointermove', move);
      bar.removeEventListener('pointerup', up);
      setSplit((s) => {
        savePageState({ split: s });
        return s;
      });
    };
    bar.addEventListener('pointermove', move);
    bar.addEventListener('pointerup', up);
  };
  return (
    <div className="split" ref={root}>
      <div className="split-device" style={{ width: `${split * 100}%` }}><DeviceView /></div>
      <div className="split-divider" role="separator" aria-orientation="vertical" onPointerDown={onDown} onDoubleClick={() => { setSplit(0.42); savePageState({ split: 0.42 }); }} />
      <div className="split-tools"><ToolTabs /></div>
    </div>
  );
}

function App() {
  return config.blocked ? <Blocked reason={config.blocked} /> : <Split />;
}

createRoot(document.getElementById('root')!).render(<App />);
announceReady();
