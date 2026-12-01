// The shop's state, one library per job, for Dockside's State tab: Redux Toolkit for the cart and
// checkout (a thunk), Zustand for favourites, Jotai for the currency, React Query for products.
import { configureStore, createAsyncThunk, createSlice, type PayloadAction } from '@reduxjs/toolkit';
import AsyncStorage from '@react-native-async-storage/async-storage';
import { QueryClient } from '@tanstack/react-query';
import { atom } from 'jotai';
import { create } from 'zustand';
import { createJSONStorage, persist } from 'zustand/middleware';

import { submitCart, type CartLine, type Product } from './api';
import { addOrder, saveCart, type Order } from './storage';

type CartState = { lines: CartLine[]; checkingOut: boolean; lastOrder: Order | null; error: string | null };
const initialState: CartState = { lines: [], checkingOut: false, lastOrder: null, error: null };

/** Sends the cart, then saves the order. A good place for a breakpoint during a demo. */
export const checkout = createAsyncThunk('orders/checkout', async (_: void, { getState }) => {
  const { cart } = getState() as { cart: CartState };
  const answer = await submitCart(cart.lines);
  const order = addOrder(answer.total, cart.lines);
  console.info('Order placed', { order: order.id, total: order.total, items: order.items.length });
  return order;
});

const cart = createSlice({
  name: 'cart',
  initialState,
  reducers: {
    restored: (state, action: PayloadAction<CartLine[]>) => {
      state.lines = action.payload;
    },
    added: (state, action: PayloadAction<Product>) => {
      const p = action.payload;
      const line = state.lines.find((l) => l.id === p.id);
      if (line) line.quantity += 1;
      else state.lines.push({ id: p.id, title: p.title, price: p.price, thumbnail: p.thumbnail, quantity: 1 });
    },
    quantityChanged: (state, action: PayloadAction<{ id: number; quantity: number }>) => {
      const { id, quantity } = action.payload;
      state.lines = quantity <= 0 ? state.lines.filter((l) => l.id !== id) : state.lines.map((l) => (l.id === id ? { ...l, quantity } : l));
    },
    removed: (state, action: PayloadAction<number>) => {
      state.lines = state.lines.filter((l) => l.id !== action.payload);
    },
  },
  extraReducers: (builder) => {
    builder
      .addCase(checkout.pending, (state) => {
        state.checkingOut = true;
        state.error = null;
      })
      .addCase(checkout.fulfilled, (state, action) => {
        state.checkingOut = false;
        state.lastOrder = action.payload;
        state.lines = [];
      })
      .addCase(checkout.rejected, (state, action) => {
        state.checkingOut = false;
        state.error = action.error.message ?? 'Checkout failed';
      });
  },
});

export const { restored, added, quantityChanged, removed } = cart.actions;

export const shopStore = configureStore({ reducer: { cart: cart.reducer } });
export type ShopState = ReturnType<typeof shopStore.getState>;
export type ShopDispatch = typeof shopStore.dispatch;

// The cart is saved to AsyncStorage on each change.
let savedLines: CartLine[] | null = null;
shopStore.subscribe(() => {
  const lines = shopStore.getState().cart.lines;
  if (lines !== savedLines) {
    savedLines = lines;
    void saveCart(lines);
  }
});

export const cartCount = (s: ShopState) => s.cart.lines.reduce((n, l) => n + l.quantity, 0);
export const cartTotal = (s: ShopState) => s.cart.lines.reduce((n, l) => n + l.quantity * l.price, 0);

/** Zustand, persisted to AsyncStorage under "shop.favourites". */
export const useFavourites = create<{ ids: number[]; toggle: (id: number) => void }>()(
  persist(
    (set) => ({
      ids: [],
      toggle: (id) => set((s) => ({ ids: s.ids.includes(id) ? s.ids.filter((x) => x !== id) : [...s.ids, id] })),
    }),
    { name: 'shop.favourites', storage: createJSONStorage(() => AsyncStorage) },
  ),
);

/** Jotai: the currency prices are shown in. */
export const currencyAtom = atom<'EUR' | 'USD'>('EUR');
currencyAtom.debugLabel = 'currency';

export const shopQueryClient = new QueryClient({ defaultOptions: { queries: { staleTime: 60_000 } } });
