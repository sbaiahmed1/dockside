// Opened by a deep link (expoapp://shop/order/1, from the URL bar or Push & Links) or a notification.
import { Stack, useLocalSearchParams } from 'expo-router';
import { ScrollView, Text, View } from 'react-native';

import { useTheme } from '@/hooks/use-theme';
import { PriceTag, Thumbnail } from '@/shop/components';
import { t } from '@/shop/i18n';
import { getOrder } from '@/shop/storage';

export default function OrderScreen() {
  const { id } = useLocalSearchParams<{ id: string }>();
  const theme = useTheme();
  const order = getOrder(Number(id));
  if (!order) return <Text style={{ padding: 24, color: theme.textSecondary }}>{t('orders.none')}</Text>;
  const ready = order.status === 'ready';
  return (
    <ScrollView style={{ backgroundColor: theme.background }} contentContainerStyle={{ padding: 20, gap: 14 }}>
      <Stack.Screen options={{ title: t('orders.order', { id: order.id }) }} />
      <View style={{ padding: 16, borderRadius: 14, backgroundColor: ready ? '#dcfce7' : '#fef9c3' }}>
        <Text style={{ fontSize: 18, fontWeight: '600', color: '#111827' }}>{ready ? t('orders.ready') : t('orders.preparing')}</Text>
      </View>
      {order.items.map((line) => (
        <View key={line.id} style={{ flexDirection: 'row', alignItems: 'center', gap: 12 }}>
          <Thumbnail uri={line.thumbnail} size={44} />
          <Text style={{ flex: 1, color: theme.text, fontSize: 16 }}>
            {line.quantity} × {line.title}
          </Text>
          <PriceTag amount={line.price * line.quantity} size={15} />
        </View>
      ))}
      <View style={{ flexDirection: 'row', justifyContent: 'space-between', marginTop: 8 }}>
        <Text style={{ color: theme.text, fontSize: 18 }}>{t('cart.total')}</Text>
        <PriceTag amount={order.total} size={20} />
      </View>
    </ScrollView>
  );
}
