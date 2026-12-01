// Where the shop keeps things, one of each kind, for Dockside's Storage and Database views.
import AsyncStorage from '@react-native-async-storage/async-storage';
import * as SecureStore from 'expo-secure-store';
import * as SQLite from 'expo-sqlite';
import { createMMKV } from 'react-native-mmkv';

import type { CartLine } from './api';

/** MMKV: small settings. */
export const settings = createMMKV({ id: 'shop-settings' });

export function countLaunch() {
  settings.set('launches', (settings.getNumber('launches') ?? 0) + 1);
  settings.set('lastOpened', new Date().toISOString());
}

/** AsyncStorage: the cart, kept between launches. */
export const saveCart = (lines: CartLine[]) => AsyncStorage.setItem('shop.cart', JSON.stringify(lines));
export async function loadCart(): Promise<CartLine[]> {
  const raw = await AsyncStorage.getItem('shop.cart');
  return raw ? (JSON.parse(raw) as CartLine[]) : [];
}

/** Secure store: the sign-in token. */
export const saveToken = (token: string) => SecureStore.setItemAsync('shop.token', token);

/** SQLite: the orders, with their lines as JSON. */
export type Order = { id: number; created: string; total: number; status: string; items: CartLine[] };

let db: SQLite.SQLiteDatabase | null = null;
function database() {
  if (!db) {
    db = SQLite.openDatabaseSync('shop.db');
    db.execSync(`CREATE TABLE IF NOT EXISTS orders (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      created TEXT NOT NULL,
      total REAL NOT NULL,
      status TEXT NOT NULL,
      items TEXT NOT NULL
    )`);
  }
  return db;
}

export function addOrder(total: number, items: CartLine[]): Order {
  const created = new Date().toISOString();
  const result = database().runSync('INSERT INTO orders (created, total, status, items) VALUES (?, ?, ?, ?)', created, total, 'preparing', JSON.stringify(items));
  return { id: Number(result.lastInsertRowId), created, total, status: 'preparing', items };
}

type Row = { id: number; created: string; total: number; status: string; items: string };
const toOrder = (row: Row): Order => ({ ...row, items: JSON.parse(row.items) as CartLine[] });

export const listOrders = (): Order[] => database().getAllSync<Row>('SELECT * FROM orders ORDER BY id DESC').map(toOrder);

export function getOrder(id: number): Order | null {
  const row = database().getFirstSync<Row>('SELECT * FROM orders WHERE id = ?', id);
  return row ? toOrder(row) : null;
}

export const markReady = (id: number) => database().runSync("UPDATE orders SET status = 'ready' WHERE id = ?", id);
