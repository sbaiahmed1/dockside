// The Ship → Health tab (docs/vscode/ship/expo-health-upgrade.md; the plugin's HealthPanel): the versions the app
// uses; Expo Doctor (summary and output); Upgrade: the newer versions (the recommended one picked), the plan
// (Package / Now / After the upgrade, the package.json diff, release notes, React Native's template changes), Apply
// and Install with its output. The state comes from the daemon (`health.get`, then `health/*` events); Run Expo
// Doctor, the diffs and Apply go through the extension's commands.
import { useEffect, useRef, useState } from 'react';
import {
  DOCTOR_ABOUT, doctorLine, planNote, planTitle, recommendedOf, targetDetail, targetName, targetsLine, UPGRADE_ABOUT,
  upgradeBusy, upgradeLine, versionsLine, withOutput,
} from '../../src/health/health';
import type { HealthDoctor, HealthOutput, HealthTargets, HealthUpgrade, HealthVersions } from '../../src/protocol/generated';
import { command, onRaw, request } from '../bus';
import { Icon } from '../Toolbar';

export function HealthView({ active }: { active: boolean }) {
  const [versions, setVersions] = useState<HealthVersions>();
  const [doctor, setDoctor] = useState<HealthDoctor>({ state: 'idle' });
  const [targets, setTargets] = useState<HealthTargets>({ state: 'idle' });
  const [upgrade, setUpgrade] = useState<HealthUpgrade>({ state: 'none' });
  const [output, setOutput] = useState('');
  const [picked, setPicked] = useState<string>();
  const read = useRef(false);

  useEffect(() => {
    const offs = [
      onRaw('health/doctor', (p) => setDoctor(p as HealthDoctor)),
      onRaw('health/targets', (p) => {
        const t = p as HealthTargets;
        setTargets(t);
        setPicked(recommendedOf(t));
      }),
      onRaw('health/upgrade', (p) => {
        const u = p as HealthUpgrade;
        setUpgrade(u);
        if (u.state === 'installing') setOutput('');
        if (u.state === 'installed') request('health.versions', {}).then(setVersions, () => undefined);
      }),
      onRaw('health/installOutput', (p) => setOutput((o) => withOutput(o, p as HealthOutput))),
    ];
    return () => offs.forEach((off) => off());
  }, []);

  useEffect(() => {
    if (!active || read.current) return;
    read.current = true;
    request('health.get', {}).then((s) => {
      setVersions(s.versions);
      setDoctor(s.doctor);
      setTargets(s.targets);
      setPicked(recommendedOf(s.targets));
      setUpgrade(s.upgrade);
      setOutput(s.output);
    }, () => undefined);
  }, [active]);

  const busy = upgradeBusy(upgrade);
  const plan = upgrade.state === 'ready' ? upgrade.plan : undefined;
  const status = upgradeLine(upgrade);
  const done = upgrade.state === 'installed';
  return (
    <div className="health">
      <div className="release-summary" role="status">{versionsLine(versions)}</div>

      <section className="health-section" aria-label="Expo Doctor">
        <h4>Expo Doctor</h4>
        <p className="muted-inline">{DOCTOR_ABOUT}</p>
        <div className="health-row">
          <button disabled={doctor.state === 'running'} onClick={() => command('dockside.runExpoDoctor')}>Run Expo Doctor</button>
          <span role="status">
            {doctor.state === 'running' && <Icon name="loading" spin />}
            {doctor.state === 'done' && <Icon name={doctor.passed ? 'pass' : 'warning'} />} {doctorLine(doctor)}
          </span>
        </div>
        {doctor.state === 'done' && doctor.output && <pre className="health-output" aria-label="Expo Doctor output">{doctor.output}</pre>}
      </section>

      <section className="health-section" aria-label="Upgrade">
        <h4>Upgrade</h4>
        <p className="muted-inline">{UPGRADE_ABOUT}</p>
        <div className="health-row">
          <button disabled={targets.state === 'loading'} onClick={() => request('health.checkVersions', {})}>Check for Newer Versions</button>
          <span role="status">{targets.state === 'loading' && <Icon name="loading" spin />} {targetsLine(targets)}</span>
        </div>
        {!!targets.targets?.length && (
          <>
            <div className="health-targets" role="listbox" aria-label="Newer versions">
              {targets.targets.map((t) => (
                <div key={t.version} role="option" tabIndex={0} aria-selected={picked === t.version}
                  className={`health-target${picked === t.version ? ' selected' : ''}`}
                  onClick={() => setPicked(t.version)} onKeyDown={(e) => e.key === 'Enter' && setPicked(t.version)}>
                  <b>{targetName(t, !!targets.expo)}</b> <span className="muted-inline">{targetDetail(t)}</span>
                  {t.recommended && <span className="health-recommended"> recommended: the next one</span>}
                  {t.latest && <i className="muted-inline"> latest</i>}
                </div>
              ))}
            </div>
            <div className="health-row">
              <button disabled={!picked || busy} onClick={() => picked && request('health.plan', { target: picked })}>Review Upgrade</button>
            </div>
          </>
        )}
        {plan && (
          <div className="health-plan" aria-label="Upgrade plan">
            <div><b>{planTitle(upgrade)}</b></div>
            <table className="health-changes">
              <thead><tr><th>Package</th><th>Now</th><th>After the upgrade</th></tr></thead>
              <tbody>{plan.changes.map((ch) => <tr key={ch.name}><td>{ch.name}</td><td>{ch.from}</td><td>{ch.to}</td></tr>)}</tbody>
            </table>
            <p className="muted-inline">{planNote(upgrade)}</p>
            <div className="health-row">
              <a href="#" onClick={(e) => { e.preventDefault(); command('dockside.healthShowDiff'); }}>Show the package.json diff</a>
              <a href="#" onClick={(e) => { e.preventDefault(); command('dockside.healthReleaseNotes', plan.notes); }}>Release notes</a>
              {plan.nativeDiffUrl && <a href="#" onClick={(e) => { e.preventDefault(); command('dockside.healthTemplateDiff'); }}>React Native’s template changes</a>}
            </div>
            <div className="health-row">
              <button onClick={() => command('dockside.healthApply')}>Apply and Install</button>
              <button className="secondary" onClick={() => request('health.cancelPlan', {})}>Cancel</button>
            </div>
          </div>
        )}
        {status && (
          <div className="health-row" role="status">
            {busy && <Icon name="loading" spin />}
            {done && <Icon name={upgrade.ok ? 'pass' : 'error'} />} {status}
            {upgrade.state === 'failed' && <button className="secondary" onClick={() => request('health.cancelPlan', {})}>Cancel</button>}
          </div>
        )}
        {(upgrade.state === 'installing' || done) && output && <pre className="health-output" aria-label="Install output">{output}</pre>}
      </section>
    </div>
  );
}
