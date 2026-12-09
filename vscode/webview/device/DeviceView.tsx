// The device: its screen from the frame socket, touch and keyboard input, and its state from the daemon.
// The webview counterpart of the plugin's DevicePanel and DeviceScreen.
import { useEffect, useRef, useState } from 'react';
import type { Button, Device, Key, Rotation, Session } from '../../src/protocol/generated';
import { command, config, on, request } from '../bus';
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
    ];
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
  const buttons = session?.capabilities.buttons ?? [];
  return (
    <div className="device">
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
      {session && session.state === 'streaming' && (
        <div className="device-toolbar" role="toolbar">
          {buttons.includes('home') && <ToolButton title="Home" onClick={() => press('home')} />}
          {buttons.includes('back') && <ToolButton title="Back" onClick={() => press('back')} />}
          {buttons.includes('appSwitch') && <ToolButton title="App Switcher" onClick={() => press('appSwitch')} />}
          {session.capabilities.rotation && <ToolButton title="Rotate Left" onClick={() => rotate(-1)} />}
          {session.capabilities.rotation && <ToolButton title="Rotate Right" onClick={() => rotate(1)} />}
          {buttons.includes('lock') && <ToolButton title="Lock" onClick={() => press('lock')} />}
        </div>
      )}
    </div>
  );
}

function ToolButton(props: { title: string; onClick(): void }) {
  return (
    <button className="tool-button" title={props.title} aria-label={props.title} onClick={props.onClick}>
      {props.title}
    </button>
  );
}

function clamp(v: number): number {
  return Math.min(1, Math.max(0, v));
}
