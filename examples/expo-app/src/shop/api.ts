// The shop's network calls, to dummyjson.com (a public fake API). Each one shows up in Dockside's
// Network tab; when the device is offline the shop falls back to the products below.
export type Product = { id: number; title: string; price: number; description: string; thumbnail: string; rating: number; stock: number };
export type CartLine = { id: number; title: string; price: number; thumbnail: string; quantity: number };

const BASE = 'https://dummyjson.com';
const FIELDS = 'title,price,description,thumbnail,rating,stock';

/** Shown when the network is not available (a talk with bad Wi-Fi). */
export const OFFLINE_PRODUCTS: Product[] = [
  { id: 16, title: 'Apple', price: 1.99, description: 'Fresh and crisp apples.', thumbnail: '', rating: 4.2, stock: 9 },
  { id: 17, title: 'Beef Steak', price: 12.99, description: 'High-quality beef steak.', thumbnail: '', rating: 4.5, stock: 3 },
  { id: 20, title: 'Cucumber', price: 1.49, description: 'Crisp and hydrating cucumbers.', thumbnail: '', rating: 4.1, stock: 40 },
  { id: 22, title: 'Eggs', price: 2.99, description: 'Fresh, farm-raised eggs.', thumbnail: '', rating: 4.6, stock: 18 },
];

async function json<T>(path: string, init?: RequestInit): Promise<T> {
  const response = await fetch(`${BASE}${path}`, { ...init, headers: { 'Content-Type': 'application/json', Accept: 'application/json', ...init?.headers } });
  if (!response.ok) throw new Error(`${init?.method ?? 'GET'} ${path} failed with ${response.status}`);
  return (await response.json()) as T;
}

export async function fetchProducts(): Promise<Product[]> {
  try {
    const page = await json<{ products: Product[] }>(`/products/category/groceries?limit=16&select=${FIELDS}`);
    return page.products;
  } catch (error) {
    console.warn('Products: offline, using the built-in list', error);
    return OFFLINE_PRODUCTS;
  }
}

export async function fetchProduct(id: number): Promise<Product> {
  try {
    return await json<Product>(`/products/${id}?select=${FIELDS}`);
  } catch {
    const offline = OFFLINE_PRODUCTS.find((p) => p.id === id);
    if (offline) return offline;
    throw new Error(`No product ${id}`);
  }
}

/** POST with a JSON body: the Network tab shows the payload and the response. */
export function submitCart(lines: CartLine[]) {
  return json<{ id: number; total: number; discountedTotal: number; totalQuantity: number }>('/carts/add', {
    method: 'POST',
    body: JSON.stringify({ userId: 1, products: lines.map((l) => ({ id: l.id, quantity: l.quantity })) }),
  });
}

/** dummyjson's public demo account. The token goes to the secure store. */
export function signIn() {
  return json<{ accessToken: string; username: string; firstName: string }>('/auth/login', {
    method: 'POST',
    body: JSON.stringify({ username: 'emilys', password: 'emilyspass', expiresInMins: 30 }),
  });
}

/** A 404, for the Network tab's failed requests. */
export const fetchMissing = () => json('/products/999999');

/** Answers after 3 s, for the waterfall. */
export const fetchSlow = () => json(`/products?limit=3&delay=3000&select=title`);
