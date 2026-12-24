import { describe, expect, it } from 'vitest';
import { InputOrder } from '../../webview/device/inputOrder';

const settle = () => new Promise((r) => setTimeout(r));

describe('the order of touches and keys', () => {
  it('sends a touch at once when nothing waits', () => {
    const log: string[] = [];
    new InputOrder().touch(() => log.push('down'));
    expect(log).toEqual(['down']);
  });

  it('holds touches until the keys and shortcuts before them are answered, also with an error', async () => {
    const log: string[] = [];
    const order = new InputOrder();
    let pasted = () => {};
    let refuse = (_: Error) => {};
    order.sent(new Promise<void>((r) => { pasted = r; }));
    order.sent(new Promise<void>((_, r) => { refuse = r; }));
    order.touch(() => log.push('down'));
    order.touch(() => log.push('up'));
    pasted();
    await settle();
    expect(log).toEqual([]);
    refuse(new Error('no device'));
    await settle();
    order.touch(() => log.push('next'));
    expect(log).toEqual(['down', 'up', 'next']);
  });
});
