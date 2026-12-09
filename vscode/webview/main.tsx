import { createRoot } from 'react-dom/client';
import { command, config } from './bus';
import { DeviceView } from './device/DeviceView';
import { ToolGroup } from './ToolGroup';
import './styles.css';

function Blocked({ reason }: { reason: string }) {
  return (
    <div className="placeholder">
      <p>{reason}</p>
      {/daemon/i.test(reason) && <button onClick={() => command('dockside.showDaemonLog')}>Show Log</button>}
    </div>
  );
}

function App() {
  if (config.blocked) return <Blocked reason={config.blocked} />;
  return config.view === 'device' ? <DeviceView /> : <ToolGroup group={config.view} />;
}

createRoot(document.getElementById('root')!).render(<App />);
