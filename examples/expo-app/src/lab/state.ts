// State libraries used by the StateLab preview (src/app/dev-lab.tsx): one store of each kind.
import { configureStore, createSlice } from '@reduxjs/toolkit';
import { QueryClient } from '@tanstack/react-query';
import { atom } from 'jotai';
import { create } from 'zustand';

/** Zustand: a cart that counts items. */
export const useCartStore = create<{ items: number; add: () => void }>((set) => ({
  items: 0,
  add: () => set((s) => ({ items: s.items + 1 })),
}));

const counter = createSlice({
  name: 'counter',
  initialState: { value: 0 },
  reducers: {
    increment: (state) => {
      state.value += 1;
    },
  },
});

export const { increment } = counter.actions;

/** Redux Toolkit: a counter slice. */
export const reduxStore = configureStore({ reducer: { counter: counter.reducer } });

/** Jotai: the theme. */
export const themeAtom = atom<'light' | 'dark'>('light');
themeAtom.debugLabel = 'themeAtom';

/** React Query: the app's client. */
export const queryClient = new QueryClient();
