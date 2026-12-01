import { useQuery } from '@tanstack/react-query';
import * as Location from 'expo-location';
import { Link, Stack, useRouter } from 'expo-router';
import { useAtom } from 'jotai';
import { useMemo, useState } from 'react';
import { FlatList, Pressable, Text, TextInput, View } from 'react-native';
import { useSelector } from 'react-redux';

import { useTheme } from '@/hooks/use-theme';
import { fetchProducts } from '@/shop/api';
import { ProductCard } from '@/shop/components';
import { t } from '@/shop/i18n';
import { cartCount, currencyAtom, useFavourites } from '@/shop/state';
import { settings } from '@/shop/storage';

const STORES = [
  { name: 'Paris Bastille', lat: 48.853, lon: 2.369 },
  { name: 'Berlin Mitte', lat: 52.52, lon: 13.405 },
  { name: 'London Soho', lat: 51.513, lon: -0.136 },
  { name: 'Cupertino', lat: 37.323, lon: -122.032 },
];

function distanceKm(a: { lat: number; lon: number }, b: { lat: number; lon: number }) {
  const rad = Math.PI / 180;
  const h = Math.sin(((b.lat - a.lat) * rad) / 2) ** 2 + Math.cos(a.lat * rad) * Math.cos(b.lat * rad) * Math.sin(((b.lon - a.lon) * rad) / 2) ** 2;
  return 12742 * Math.asin(Math.sqrt(h));
}

/** The nearest store, from the device's location (set it in Device Settings → Location). */
function NearestStore() {
  const theme = useTheme();
  const [text, setText] = useState<string | null>(null);
  const find = async () => {
    const { status } = await Location.requestForegroundPermissionsAsync();
    if (status !== 'granted') {
      setText('Location permission denied');
      return;
    }
    const here = await Location.getCurrentPositionAsync({});
    const me = { lat: here.coords.latitude, lon: here.coords.longitude };
    const best = STORES.map((s) => ({ s, km: distanceKm(me, s) })).sort((a, b) => a.km - b.km)[0];
    console.log('Location', me, '→', best.s.name);
    setText(t('shop.nearest', { store: best.s.name, km: Math.round(best.km) }));
  };
  return (
    <Pressable accessibilityRole="button" onPress={find} style={{ padding: 12, borderRadius: 12, backgroundColor: theme.backgroundElement }}>
      <Text style={{ color: theme.text, fontSize: 15 }}>📍 {text ?? t('shop.findStore')}</Text>
    </Pressable>
  );
}

export default function ShopScreen() {
  const theme = useTheme();
  const router = useRouter();
  const [query, setQuery] = useState(settings.getString('lastSearch') ?? '');
  const [currency, setCurrency] = useAtom(currencyAtom);
  const favourites = useFavourites();
  const count = useSelector(cartCount);
  const products = useQuery({ queryKey: ['products'], queryFn: fetchProducts });
  const shown = useMemo(
    () => (products.data ?? []).filter((p) => p.title.toLowerCase().includes(query.trim().toLowerCase())),
    [products.data, query],
  );

  return (
    <>
      <Stack.Screen
        options={{
          headerRight: () => (
            <View style={{ flexDirection: 'row', gap: 16, alignItems: 'center' }}>
              <Pressable accessibilityRole="button" accessibilityLabel="Currency" onPress={() => setCurrency(currency === 'EUR' ? 'USD' : 'EUR')}>
                <Text style={{ color: theme.text, fontSize: 15 }}>{currency}</Text>
              </Pressable>
              <Link href="/shop/orders" style={{ color: theme.text, fontSize: 15 }}>{t('orders.title')}</Link>
              <Link href="/shop/cart" accessibilityLabel={`${t('cart.title')}, ${count}`} style={{ color: theme.text, fontSize: 15, fontWeight: '600' }}>
                🛒 {count}
              </Link>
            </View>
          ),
        }}
      />
      <FlatList
        contentInsetAdjustmentBehavior="automatic"
        style={{ backgroundColor: theme.background }}
        contentContainerStyle={{ padding: 16, gap: 10 }}
        data={shown}
        keyExtractor={(p) => String(p.id)}
        refreshing={products.isFetching}
        onRefresh={() => products.refetch()}
        ListHeaderComponent={
          <View style={{ gap: 10, marginBottom: 6 }}>
            <TextInput
              testID="search"
              placeholder={t('shop.search')}
              placeholderTextColor={theme.textSecondary}
              value={query}
              onChangeText={(text) => {
                setQuery(text);
                settings.set('lastSearch', text);
              }}
              style={{ height: 44, borderRadius: 12, paddingHorizontal: 12, backgroundColor: theme.backgroundElement, color: theme.text, fontSize: 16 }}
            />
            <NearestStore />
          </View>
        }
        renderItem={({ item, index }) => (
          <ProductCard
            product={item}
            index={index}
            favourite={favourites.ids.includes(item.id)}
            onFavourite={() => favourites.toggle(item.id)}
            onPress={() => router.push({ pathname: '/shop/[id]', params: { id: String(item.id) } })}
          />
        )}
        ListEmptyComponent={<Text style={{ color: theme.textSecondary, textAlign: 'center', marginTop: 40 }}>{products.isLoading ? 'Loading…' : 'Nothing found'}</Text>}
      />
    </>
  );
}
