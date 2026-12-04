// The shop's own debugging tools, shown in Dockside's App tab (and given to AI agents through its
// MCP tools): commands that put the app in a state worth testing, and panels of what it holds.
import { command, panel } from 'dockside-preview';

import { added, cartCount, cartTotal, restored, shopStore, useFavourites } from '@/shop/state';
import { listOrders, settings } from '@/shop/storage';

command(
  'Fill the cart',
  ({ items, price }) => {
    const count = Number(items);
    for (let i = 1; i <= count; i++) {
      shopStore.dispatch(added({ id: 900 + i, title: `Test item ${i}`, price: Number(price), description: '', thumbnail: '', rating: 0, stock: 1 }));
    }
    return { lines: shopStore.getState().cart.lines.length, total: cartTotal(shopStore.getState()) };
  },
  {
    description: 'Adds test items to the cart, to try the cart and checkout without browsing.',
    args: { items: { type: 'number', default: 3 }, price: { type: 'number', default: 4.5, description: 'Price of each item' } },
  },
);

command('Empty the cart', () => {
  shopStore.dispatch(restored([]));
  return 'The cart is empty.';
});

command(
  'Set favourites',
  ({ ids }) => {
    const wanted = String(ids).split(',').map((s) => Number(s.trim())).filter((n) => Number.isFinite(n) && n > 0);
    useFavourites.setState({ ids: wanted });
    return { ids: wanted };
  },
  { description: 'Replaces the favourite products.', args: { ids: { type: 'string', default: '1,2,3', description: 'Product ids, comma separated' } } },
);

panel('Cart', () => ({ count: cartCount(shopStore.getState()), total: cartTotal(shopStore.getState()), lines: shopStore.getState().cart.lines }), {
  description: 'What is in the cart now.',
});

panel('Orders', () => listOrders(), { description: 'The orders in the SQLite database, newest first.' });

panel('Launches', () => ({ launches: settings.getNumber('launches'), lastOpened: settings.getString('lastOpened') }));
