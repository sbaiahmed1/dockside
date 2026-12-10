// The tools, as in the plugin's ToolTabs: a row of groups, then the chosen group's tabs, always in the same
// order (the rows wrap when narrow, so no tab moves). The group and each group's tab are remembered.
import { useEffect, useState } from 'react';
import { TOOL_GROUPS, type ToolGroupName } from '../src/webview-messages';
import { onRaw, pageState, savePageState } from './bus';
import { ComponentsView } from './components/ComponentsView';
import { StylesView } from './style/StylesView';
import { AccessibilityView } from './a11y/AccessibilityView';
import { PreviewsView } from './preview/PreviewsView';
import { DesignView } from './design/DesignView';
import { AnimationsView } from './animation/AnimationsView';
import { CrashesView } from './crashes/CrashesView';
import { TimelineView } from './timeline/TimelineView';
import { PerformanceView } from './perf/PerformanceView';
import { StateView } from './state/StateView';
import { StorageView } from './storage/StorageView';
import { AppToolsView } from './apptools/AppToolsView';
import { LogsView } from './logs/LogsView';
import { NetworkView } from './network/NetworkView';
import { OutputView } from './output/OutputView';
import { ReleaseView } from './release/ReleaseView';
import { BundleView } from './bundle/BundleView';
import { LocalizationView } from './l10n/LocalizationView';
import { EasView } from './eas/EasView';
import { HealthView } from './health/HealthView';
import { NewArchView } from './arch/NewArchView';
import { PushView } from './push/PushView';

const GROUPS = Object.keys(TOOL_GROUPS) as ToolGroupName[];

function groupOf(tab: string): ToolGroupName | undefined {
  return GROUPS.find((g) => TOOL_GROUPS[g].tools.some((t) => t.toLowerCase() === tab.toLowerCase()));
}

export function ToolTabs() {
  const saved = pageState();
  const [group, setGroup] = useState<ToolGroupName>(() => (GROUPS.includes(saved.group as ToolGroupName) ? saved.group as ToolGroupName : 'inspect'));
  const [tabs, setTabs] = useState<Record<string, string>>(() => saved.tabs ?? {});
  const tools = TOOL_GROUPS[group].tools;
  const tab = tools.includes(tabs[group]) ? tabs[group] : tools[0];
  // Tools stay mounted once opened, so a tab keeps its state (scroll, output) when another is shown.
  const [opened, setOpened] = useState<Set<string>>(() => new Set([tab]));

  useEffect(() => savePageState({ group, tabs }), [group, tabs]);
  useEffect(() => setOpened((o) => (o.has(tab) ? o : new Set(o).add(tab))), [tab]);
  useEffect(() => onRaw('view/showTab', (p) => {
    const wanted = String((p as { tab: string }).tab);
    const g = groupOf(wanted);
    if (!g) return;
    setGroup(g);
    setTabs((t) => ({ ...t, [g]: TOOL_GROUPS[g].tools.find((x) => x.toLowerCase() === wanted.toLowerCase())! }));
  }), []);

  return (
    <div className="tool-tabs">
      <div className="group-row" role="tablist" aria-label="Tool groups">
        {GROUPS.map((g) => (
          <button key={g} role="tab" aria-selected={g === group} className={g === group ? 'group selected' : 'group'} onClick={() => setGroup(g)}>
            {TOOL_GROUPS[g].title}
          </button>
        ))}
      </div>
      <div className="tab-row" role="tablist" aria-label={TOOL_GROUPS[group].title}>
        {tools.map((t) => (
          <button key={t} role="tab" aria-selected={t === tab} className={t === tab ? 'tab selected' : 'tab'} onClick={() => setTabs((x) => ({ ...x, [group]: t }))}>
            {t}
          </button>
        ))}
      </div>
      {[...opened].map((t) => (
        <div key={t} className="tab-panel" role="tabpanel" hidden={t !== tab}>
          <Tool name={t} active={t === tab} />
        </div>
      ))}
    </div>
  );
}

function Tool({ name, active }: { name: string; active: boolean }) {
  if (name === 'Components') return <ComponentsView active={active} />;
  if (name === 'Styles') return <StylesView active={active} />;
  if (name === 'Previews') return <PreviewsView active={active} />;
  if (name === 'Accessibility') return <AccessibilityView active={active} />;
  if (name === 'Design') return <DesignView active={active} />;
  if (name === 'Animations') return <AnimationsView active={active} />;
  if (name === 'Timeline') return <TimelineView active={active} />;
  if (name === 'Performance') return <PerformanceView active={active} />;
  if (name === 'State') return <StateView active={active} />;
  if (name === 'Storage') return <StorageView active={active} />;
  if (name === 'App') return <AppToolsView active={active} />;
  if (name === 'Metro') return <OutputView kind="metro" />;
  if (name === 'Build') return <OutputView kind="build" />;
  if (name === 'Native Logs') return <OutputView kind="nativeLog" />;
  if (name === 'Logs') return <LogsView />;
  if (name === 'Network') return <NetworkView />;
  if (name === 'Crashes') return <CrashesView />;
  if (name === 'Release') return <ReleaseView active={active} />;
  if (name === 'Bundle') return <BundleView active={active} />;
  if (name === 'Localization') return <LocalizationView active={active} />;
  if (name === 'EAS') return <EasView active={active} />;
  if (name === 'Health') return <HealthView active={active} />;
  if (name === 'New Arch') return <NewArchView active={active} />;
  if (name === 'Push & Links') return <PushView active={active} />;
  return <p className="muted">{name} is not in the VS Code extension yet.</p>;
}
