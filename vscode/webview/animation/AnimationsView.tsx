// The Animations tab (docs/vscode/inspect/animations.md; the plugin's AnimationsPanel): Reanimated's clock slowed,
// paused and moved on frame by frame, Android's native animations slowed with it, and the touch areas of Gesture
// Handler and React Native's touchables, listed here and drawn on the device.
import { useEffect, useState } from 'react';
import type { AnimationClock, Device, TouchAreas } from '../../src/protocol/generated';
import { SPEEDS, areaDetails, clockText, small, speedLabel } from '../../src/animation/speeds';
import { command, on, request } from '../bus';
import { Icon } from '../Toolbar';

export function AnimationsView({ active }: { active: boolean }) {
  const [clock, setClock] = useState<AnimationClock>();
  const [touch, setTouch] = useState<TouchAreas>({ shown: false, areas: [], minimum: 44 });
  const [device, setDevice] = useState<Device | null>();
  const [selected, setSelected] = useState<number>();
  const [note, setNote] = useState<string>();
  const [slowNative, setSlowNative] = useState(true);

  useEffect(() => {
    const load = () => request('animation.state', {}).then((s) => {
      setClock(s.clock);
      setTouch(s.touchAreas);
      setSlowNative(s.slowNative);
    }, () => undefined);
    const offs = [
      on('animation/clock', (c) => {
        setClock(c);
        setNote(undefined);
      }),
      on('touchAreas/list', setTouch),
      on('device/selected', (e) => setDevice(e.device)),
    ];
    void load();
    void request('device.getState', {}).then((s) => setDevice(s.selected), () => undefined);
    return () => offs.forEach((off) => off());
  }, []);
  // Leaving the tab takes the outline of the chosen area away.
  useEffect(() => {
    if (!active && selected !== undefined) void request('touchAreas.select', {}).catch(() => undefined);
  }, [active]);

  const act = (p: Promise<AnimationClock>) => void p.then(setClock, (e: Error) => setNote(e.message));
  const select = (id: number) => {
    setSelected(id);
    void request('touchAreas.select', { id }).catch(() => undefined);
  };
  const open = (id: number) => void request('touchAreas.open', { id }).then((r) => setNote(r.opened ? undefined : r.message ?? undefined), (e: Error) => setNote(e.message));

  const usable = !clock?.error;
  return (
    <div className="animations">
      <p className="muted"><b>Reanimated</b>: every worklet animation, layout animation and keyframe runs on this clock.</p>
      <div className="design-row" role="radiogroup" aria-label="Speed">
        <span>Speed:</span>
        <span className="segmented">
          {SPEEDS.map((s) => (
            <button key={s} role="radio" aria-checked={clock?.speed === s} className={clock?.speed === s ? 'segment selected' : 'segment'}
              onClick={() => act(request('animation.setSpeed', { speed: s }))}>{speedLabel(s)}</button>
          ))}
        </span>
      </div>
      <div className="design-row">
        <button onClick={() => act(request('animation.setPaused', { paused: !clock?.paused }))}>
          <Icon name={clock?.paused ? 'debug-continue' : 'debug-pause'} /> {clock?.paused ? 'Resume' : 'Pause'}
        </button>
        <button disabled={!usable} title="Move the paused animations on by one frame (1/60 s)" onClick={() => act(request('animation.step', { frames: 1 }))}>
          <Icon name="debug-step-over" /> Next Frame
        </button>
        <button disabled={!usable} title="Move the paused animations on by ten frames" onClick={() => act(request('animation.step', { frames: 10 }))}>+10 Frames</button>
        <button title="Full speed, running" onClick={() => act(request('animation.reset', {}))}><Icon name="discard" /> Normal</button>
      </div>
      {device?.platform !== 'ios' && (
        <div className="design-row">
          <label title="The dockside.animations.slowAndroidNative setting">
            <input type="checkbox" checked={slowNative} onChange={(e) => {
              setSlowNative(e.target.checked);
              command('dockside.animations.setSlowNative', e.target.checked);
            }} /> Slow Android's native animations too (screen transitions, native-driven Animated)
          </label>
        </div>
      )}
      <p className="animations-status" role="status">{note ?? clockText(clock)}{clock && !clock.error && clock.frames > 0 ? ` ${clock.frames} frames drawn.` : ''}</p>
      <p className="muted"><b>Touch areas</b>: Gesture Handler's gestures and React Native's touchables, grown by hitSlop (dashed). Orange: smaller than the minimum touch size.</p>
      <div className="design-row">
        <label><input type="checkbox" checked={touch.shown} onChange={(e) => void request('touchAreas.setShown', { on: e.target.checked })} /> Show touch areas on the device</label>
      </div>
      <ul className="touch-list" role="listbox" aria-label="Touch areas">
        {touch.areas.length === 0 && <li className="muted">{touch.shown ? 'No touch areas on this screen.' : 'Turn on the touch areas to list them'}</li>}
        {touch.areas.map((a) => (
          <li key={a.id} role="option" aria-selected={a.id === selected} className={a.id === selected ? 'selected' : ''} title="Double-click to open the code"
            onClick={() => select(a.id)} onDoubleClick={() => open(a.id)}>
            <Icon name={a.gestureHandler ? 'target' : 'symbol-method'} />
            <b className={a.enabled ? (small(a, touch.minimum) ? 'touch-small' : '') : 'muted'}>{a.kind}</b>
            <span className="muted">{areaDetails(a).join('  ')}</span>
          </li>
        ))}
      </ul>
    </div>
  );
}
