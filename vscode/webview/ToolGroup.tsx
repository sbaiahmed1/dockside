// A group of tools as tabs (from ToolTabs.kt): lazy, the last tab remembered in the view's state. The tools
// themselves come with their feature documents; until then each tab says so.
import { useEffect, useState } from 'react';
import { TOOL_GROUPS, type ViewName } from '../src/webview-messages';
import { onRaw, vscode } from './bus';

export function ToolGroup({ group }: { group: Exclude<ViewName, 'device'> }) {
  const tabs = TOOL_GROUPS[group];
  const [tab, setTab] = useState<string>(() => vscode.getState<{ tab?: string }>()?.tab ?? tabs[0]);
  useEffect(() => vscode.setState({ tab }), [tab]);
  useEffect(() => onRaw('view/showTab', (p) => {
    const wanted = tabs.find((t) => t.toLowerCase() === String((p as { tab: string }).tab).toLowerCase());
    if (wanted) setTab(wanted);
  }), [tabs]);
  return (
    <div className="tool-group">
      <div className="tabs" role="tablist">
        {tabs.map((t) => (
          <button key={t} role="tab" aria-selected={t === tab} className={t === tab ? 'tab selected' : 'tab'} onClick={() => setTab(t)}>{t}</button>
        ))}
      </div>
      <div className="tab-panel" role="tabpanel">
        <p className="muted">{tab} is not in the VS Code extension yet.</p>
      </div>
    </div>
  );
}
