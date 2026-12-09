import { describe, expect, it } from 'vitest';
import { describeTarget, routeChoices } from '../../src/router/routes';

describe('route picker', () => {
  const routes = ['/', '/explore', '/shop/cart'];

  it('lists the known routes and marks the current one', () => {
    const choices = routeChoices(routes, '', '/explore');
    expect(choices.map((c) => c.target)).toEqual(routes);
    expect(choices[1].description).toBe('current');
    expect(choices[0].description).toBeUndefined();
  });

  it('offers what was typed first when it is not a known route', () => {
    const choices = routeChoices(routes, ' expoapp://explore ', undefined);
    expect(choices[0]).toEqual({ label: 'expoapp://explore', description: 'Open as a deep link', target: 'expoapp://explore' });
    expect(choices).toHaveLength(4);
    expect(routeChoices(routes, '/explore').map((c) => c.target)).toEqual(routes);
  });

  it('says how a target is opened', () => {
    expect(describeTarget('/tmp-route')).toBe('Open this path');
    expect(describeTarget('Home › Details')).toBe('Navigate to these route names');
  });
});
