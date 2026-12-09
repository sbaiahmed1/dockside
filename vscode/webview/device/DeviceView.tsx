// The device side of the panel: the device picker, the app's toolbar (run, stop, reload), the screen's toolbar
// (hardware buttons, rotation), the screen from the frame socket with touch and keyboard input, and a status
// line. The webview counterpart of the plugin's DevicePanel and DeviceScreen.
import { useEffect, useRef, useState } from 'react';
import type { Button, Device, FlavorState, Key, MetroStatus, Rotation, RunStatus, Session } from '../../src/protocol/generated';
import { command, config, on, request } from '../bus';
import { Icon, ToolbarButton } from '../Toolbar';
import { type DecodedFrame, FrameSocket } from './frames';

const ROTATIONS: Rotation[] = ['portrait', 'landscapeLeft', 'portraitUpsideDown', 'landscapeRight'];

const SPECIAL_KEYS: Record<string, Key> = {
  Enter: 'enter', Escape: 'escape', Backspace: 'backspace', Tab: 'tab', Delete: 'delete',
  ArrowRight: 'arrowRight', ArrowLeft: 'arrowLeft', ArrowDown: 'arrowDown', ArrowUp: 'arrowUp',
};

interface Placed {
  /** The displayed screen, in CSS pixels of the canvas. */
  x: number;
  y: number;
  width: number;
  height: number;
}

export function DeviceView() {
  const [selected, setSelected] = useState<Device | undefined>();
  const [session, setSession] = useState<Session | undefined>();
  const [activity, setActivity] = useState<string | undefined>();
  const [hasFrame, setHasFrame] = useState(false);
  const [run, setRun] = useState<RunStatus>({ state: 'idle' });
  const [metro, setMetro] = useState<MetroStatus>({ state: 'stopped', external: false });
  const [flavor, setFlavor] = useState<FlavorState | undefined>();
  const orientation = useRef(0);
  const canvas = useRef<HTMLCanvasElement>(null);
  const socket = useRef<FrameSocket | undefined>(undefined);
  const placed = useRef<Placed | undefined>(undefined);

  useEffect(() => {
    void request('device.getState', {}).then((s) => {
      setSelected(s.selected);
      setSession(s.session);
      setActivity(s.activity);
    });
    const offs = [
      on('device/selected', (e) => setSelected(e.device)),
      on('device/session', (e) => {
        setSession(e.session);
        orientation.current = 0;
        if (!e.session) setHasFrame(false);
      }),
      on('device/activity', (e) => setActivity(e.text)),
      on('run/state', setRun),
      on('metro/state', setMetro),
      on('flavor/changed', setFlavor),
    ];
    void request('flavor.list', {}).then(setFlavor, () => undefined);
    void request('run.getState', {}).then((s) => {
      setRun(s.run);
      setMetro(s.metro);
    }, () => undefined);
    return () => offs.forEach((off) => off());
  }, []);

  useEffect(() => {
    const el = canvas.current;
    if (!el || !config.frames) return;
    const ctx = el.getContext('2d')!;
    let latest: DecodedFrame | undefined;
    let drawn = true;
    let raf = 0;

    const draw = () => {
      raf = requestAnimationFrame(draw);
      if (drawn || !latest) return;
      drawn = true;
      const dpr = window.devicePixelRatio || 1;
      const w = Math.round(el.clientWidth * dpr);
      const h = Math.round(el.clientHeight * dpr);
      if (el.width !== w || el.height !== h) {
        el.width = w;
        el.height = h;
      }
      const f = latest;
      const turned = f.rotation % 2 === 1;
      const shownW = turned ? f.bitmap.height : f.bitmap.width;
      const shownH = turned ? f.bitmap.width : f.bitmap.height;
      const scale = Math.min(w / shownW, h / shownH);
      const dw = shownW * scale;
      const dh = shownH * scale;
      const dx = (w - dw) / 2;
      const dy = (h - dh) / 2;
      placed.current = { x: dx / dpr, y: dy / dpr, width: dw / dpr, height: dh / dpr };
      ctx.clearRect(0, 0, w, h);
      ctx.save();
      ctx.translate(dx + dw / 2, dy + dh / 2);
      ctx.rotate((Math.PI / 2) * f.rotation);
      const iw = (turned ? dh : dw);
      const ih = (turned ? dw : dh);
      ctx.drawImage(f.bitmap, -iw / 2, -ih / 2, iw, ih);
      ctx.restore();
    };
    raf = requestAnimationFrame(draw);

    const viewport = () => {
      const dpr = window.devicePixelRatio || 1;
      socket.current?.send({ t: 'viewport', w: Math.round(el.clientWidth * dpr), h: Math.round(el.clientHeight * dpr) });
    };
    const visible = () => socket.current?.send({ t: 'visible', v: document.visibilityState === 'visible' });
    const url = `ws://127.0.0.1:${config.frames.port}/frames/main?key=${encodeURIComponent(config.frames.key)}`;
    socket.current = new FrameSocket(
      url,
      (frame) => {
        latest?.bitmap.close();
        latest = frame;
        drawn = false;
        setHasFrame(true);
      },
      () => {
        viewport();
        visible();
      },
    );
    let resizeTimer = 0;
    const resized = new ResizeObserver(() => {
      drawn = false;
      clearTimeout(resizeTimer);
      resizeTimer = window.setTimeout(viewport, 150);
    });
    resized.observe(el);
    document.addEventListener('visibilitychange', visible);
    return () => {
      cancelAnimationFrame(raf);
      resized.disconnect();
      document.removeEventListener('visibilitychange', visible);
      socket.current?.close();
      latest?.bitmap.close();
    };
  }, []);

  // Pointer input: fractions of the screen as displayed (the daemon maps rotation).
  useEffect(() => {
    const el = canvas.current;
    if (!el) return;
    let down = false;
    let pinch = false;
    let move: { x: number; y: number } | undefined;
    let moveFrame = 0;
    const at = (e: PointerEvent) => {
      const p = placed.current;
      if (!p) return undefined;
      const r = el.getBoundingClientRect();
      return { x: clamp((e.clientX - r.left - p.x) / p.width), y: clamp((e.clientY - r.top - p.y) / p.height) };
    };
    const send = (phase: 'down' | 'move' | 'up', point: { x: number; y: number }) => {
      const points = pinch ? [point, { x: 1 - point.x, y: 1 - point.y }] : [point];
      socket.current?.send({ t: 'touch', phase, points });
    };
    const onDown = (e: PointerEvent) => {
      const p = at(e);
      if (!p || e.button !== 0) return;
      el.focus();
      el.setPointerCapture(e.pointerId);
      down = true;
      pinch = e.altKey && !!session?.capabilities.multiTouch;
      send('down', p);
    };
    const onMove = (e: PointerEvent) => {
      if (!down) return;
      move = at(e);
      if (!moveFrame) {
        moveFrame = requestAnimationFrame(() => {
          moveFrame = 0;
          if (move && down) send('move', move);
        });
      }
    };
    const onUp = (e: PointerEvent) => {
      if (!down) return;
      down = false;
      const p = at(e) ?? move;
      if (p) send('up', p);
    };
    el.addEventListener('pointerdown', onDown);
    el.addEventListener('pointermove', onMove);
    el.addEventListener('pointerup', onUp);
    el.addEventListener('pointercancel', onUp);
    return () => {
      el.removeEventListener('pointerdown', onDown);
      el.removeEventListener('pointermove', onMove);
      el.removeEventListener('pointerup', onUp);
      el.removeEventListener('pointercancel', onUp);
    };
  }, [session]);

  const onKeyDown = (e: React.KeyboardEvent) => {
    if (e.metaKey || e.ctrlKey) return;
    const key = SPECIAL_KEYS[e.key];
    if (key) void request('device.key', { key }).catch(() => undefined);
    else if (e.key.length === 1) void request('device.key', { text: e.key }).catch(() => undefined);
    else return;
    e.preventDefault();
  };

  const press = (button: Button) => void request('device.button', { button }).catch(() => undefined);
  const rotate = (by: number) => {
    orientation.current = (orientation.current + by + 4) % 4;
    void request('device.rotate', { orientation: ROTATIONS[orientation.current] }).catch(() => undefined);
  };

  const message = activity
    ?? (!selected ? undefined : session?.state === 'failed' ? session.message ?? `Could not show ${selected.name}.`
      : !hasFrame ? `Connecting to ${selected.name}…` : undefined);
  const caps = session?.state === 'streaming' ? session.capabilities : undefined;
  const has = (b: Button) => !caps || caps.buttons.includes(b);
  const working = run.state === 'working';
  // As the plugin's Stop: the pipeline, or a bundler (ours or reused).
  const stoppable = working || run.state === 'launched' || metro.state !== 'stopped';
  const launched = run.state === 'launched';
  const status = working ? run.step
    : run.state === 'failed' ? run.message
      : [launched ? `${run.appId ?? 'The app'} is running.` : undefined, metroPhrase(metro)].filter(Boolean).join(' ') || undefined;
  return (
    <div className="device">
      <div className="device-header">
        <button className="device-picker" title="Choose a simulator, emulator or phone" onClick={() => command('dockside.selectDevice')}>
          <Icon name="device-mobile" />
          <span className="device-name">{selected ? `${selected.name}` : 'No device'}</span>
          {selected && <span className="muted-inline">{selected.osVersion}</span>}
          <Icon name="chevron-down" />
        </button>
        {!!flavor?.flavors?.length && (
          <button className="device-picker flavor-picker" title="Choose the flavour Run App uses" onClick={() => command('dockside.selectFlavor')}>
            <Icon name="layers" />
            <span className="device-name">{flavor.selected ?? 'Flavour'}</span>
            <Icon name="chevron-down" />
          </button>
        )}
      </div>
      <div className="toolbar" role="toolbar" aria-label="App">
        <ToolbarButton icon="play" title="Run App" disabled={!selected || working} onClick={() => command('dockside.run')} />
        <ToolbarButton icon="tools" title="Rebuild and Run App" disabled={!selected} onClick={() => command('dockside.rebuildAndRun')} />
        <ToolbarButton icon="debug-stop" title="Stop" disabled={!stoppable} onClick={() => command('dockside.stop')} />
        <ToolbarButton icon="refresh" title="Reload JavaScript" disabled={!launched} onClick={() => command('dockside.reload')} />
        <ToolbarButton icon="menu" title="Open Dev Menu" disabled={!launched} onClick={() => command('dockside.openDevMenu')} />
        <span className="toolbar-separator" />
        <ToolbarButton icon="debug-disconnect" title="Shut Down Device" disabled={!selected} onClick={() => command('dockside.shutdownDevice')} />
      </div>
      <div className="toolbar" role="toolbar" aria-label="Screen">
        {has('home') && <ToolbarButton icon="home" title="Home" disabled={!caps} onClick={() => press('home')} />}
        {has('back') && <ToolbarButton icon="arrow-left" title="Back" disabled={!caps} onClick={() => press('back')} />}
        {has('appSwitch') && <ToolbarButton icon="multiple-windows" title="App Switcher" disabled={!caps} onClick={() => press('appSwitch')} />}
        <ToolbarButton icon="discard" title="Rotate Left" disabled={!caps?.rotation} onClick={() => rotate(-1)} />
        <ToolbarButton icon="redo" title="Rotate Right" disabled={!caps?.rotation} onClick={() => rotate(1)} />
        {has('lock') && <ToolbarButton icon="lock" title="Lock" disabled={!caps} onClick={() => press('lock')} />}
      </div>
      <div className="device-screen">
        <canvas ref={canvas} tabIndex={0} onKeyDown={onKeyDown} aria-label={selected ? `${selected.name} screen` : 'Device screen'}
          style={{ visibility: hasFrame && session ? 'visible' : 'hidden' }} />
        {!selected && !activity && (
          <div className="placeholder">
            <p>No device selected.</p>
            <button onClick={() => command('dockside.selectDevice')}>Select a Device</button>
          </div>
        )}
        {message && <div className="placeholder"><p>{message}</p></div>}
      </div>
      <div className={run.state === 'failed' ? 'device-status error' : 'device-status'} title={status}>
        {working && <Icon name="loading" spin />}
        {status}
      </div>
    </div>
  );
}

function metroPhrase(m: MetroStatus): string | undefined {
  if (m.state === 'running') return `Metro on port ${m.port}${m.external ? ' (started outside Dockside)' : ''}.`;
  if (m.state === 'starting') return `Metro starting on port ${m.port}…`;
  if (m.state === 'failed') return m.message ?? 'Metro failed.';
  return undefined;
}

function clamp(v: number): number {
  return Math.min(1, Math.max(0, v));
}
