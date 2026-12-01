import { useQuery } from '@tanstack/react-query';
import { Stack, useLocalSearchParams } from 'expo-router';
import { ScrollView, Text, View } from 'react-native';
import { useDispatch } from 'react-redux';

import { useTheme } from '@/hooks/use-theme';
import { fetchProduct } from '@/shop/api';
import { AddButton, PriceTag, Thumbnail } from '@/shop/components';
import { added } from '@/shop/state';

export default function ProductScreen() {
  const { id } = useLocalSearchParams<{ id: string }>();
  const theme = useTheme();
  const dispatch = useDispatch();
  const product = useQuery({ queryKey: ['product', id], queryFn: () => fetchProduct(Number(id)) });
  const p = product.data;
  if (!p) return <Text style={{ padding: 24, color: theme.textSecondary }}>{product.error ? String(product.error) : 'Loading…'}</Text>;
  return (
    <ScrollView style={{ backgroundColor: theme.background }} contentContainerStyle={{ padding: 20, gap: 16 }}>
      <Stack.Screen options={{ title: p.title }} />
      <View style={{ alignItems: 'center' }}>
        <Thumbnail uri={p.thumbnail} size={220} />
      </View>
      <Text accessibilityRole="header" style={{ fontSize: 28, fontWeight: '700', color: theme.text }}>{p.title}</Text>
      <PriceTag amount={p.price} size={24} />
      <Text style={{ fontSize: 16, lineHeight: 22, color: theme.textSecondary }}>{p.description}</Text>
      <Text style={{ fontSize: 14, color: theme.textSecondary }}>★ {p.rating.toFixed(1)}</Text>
      <AddButton
        onPress={() => {
          dispatch(added(p));
          console.log('Added to cart', { id: p.id, title: p.title, price: p.price });
          if (p.stock < 5) console.warn(`Low stock for ${p.title}: ${p.stock} left`);
        }}
      />
    </ScrollView>
  );
}
