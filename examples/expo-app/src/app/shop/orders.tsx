import { useFocusEffect, useRouter } from 'expo-router';
import { useCallback, useState } from 'react';
import { FlatList, Pressable, Text, View } from 'react-native';

import { useTheme } from '@/hooks/use-theme';
import { PriceTag } from '@/shop/components';
import { t } from '@/shop/i18n';
import { listOrders, type Order } from '@/shop/storage';

export default function OrdersScreen() {
  const theme = useTheme();
  const router = useRouter();
  const [orders, setOrders] = useState<Order[]>([]);
  useFocusEffect(useCallback(() => setOrders(listOrders()), []));
  return (
    <FlatList
      contentInsetAdjustmentBehavior="automatic"
      style={{ backgroundColor: theme.background }}
      contentContainerStyle={{ padding: 16, gap: 10 }}
      data={orders}
      keyExtractor={(o) => String(o.id)}
      ListEmptyComponent={<Text style={{ color: theme.textSecondary, textAlign: 'center', marginTop: 40 }}>{t('orders.none')}</Text>}
      renderItem={({ item }) => (
        <Pressable
          accessibilityRole="button"
          onPress={() => router.push({ pathname: '/shop/order/[id]', params: { id: String(item.id) } })}
          style={{ padding: 14, borderRadius: 14, backgroundColor: theme.backgroundElement, flexDirection: 'row', justifyContent: 'space-between', alignItems: 'center' }}>
          <View style={{ gap: 4 }}>
            <Text style={{ color: theme.text, fontSize: 16, fontWeight: '600' }}>{t('orders.order', { id: item.id })}</Text>
            <Text style={{ color: theme.textSecondary, fontSize: 13 }}>
              {new Date(item.created).toLocaleString()} · {item.status === 'ready' ? t('orders.ready') : t('orders.preparing')}
            </Text>
          </View>
          <PriceTag amount={item.total} />
        </Pressable>
      )}
    />
  );
}
