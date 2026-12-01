import * as LocalAuthentication from 'expo-local-authentication';
import * as Notifications from 'expo-notifications';
import { useRouter } from 'expo-router';
import { ActivityIndicator, Pressable, ScrollView, Text, View } from 'react-native';
import { useDispatch, useSelector } from 'react-redux';

import { useTheme } from '@/hooks/use-theme';
import { CartRow, PriceTag, shopStyles } from '@/shop/components';
import { t } from '@/shop/i18n';
import { cartTotal, checkout, quantityChanged, removed, type ShopDispatch, type ShopState } from '@/shop/state';

/** Face ID / fingerprint before paying, when the device has it (match or fail it from Device Settings). */
async function confirmWithBiometrics(): Promise<boolean> {
  if (!(await LocalAuthentication.hasHardwareAsync()) || !(await LocalAuthentication.isEnrolledAsync())) return true;
  const result = await LocalAuthentication.authenticateAsync({ promptMessage: t('cart.confirm') });
  return result.success;
}

/** "Order ready" five seconds after checkout. Tapping it opens the order. */
async function notifyWhenReady(id: number) {
  const { status } = await Notifications.requestPermissionsAsync();
  if (status !== 'granted') return;
  await Notifications.scheduleNotificationAsync({
    content: { title: t('orders.readyTitle', { id }), body: t('orders.ready'), data: { orderId: id, url: `expoapp://shop/order/${id}` } },
    trigger: { type: Notifications.SchedulableTriggerInputTypes.TIME_INTERVAL, seconds: 5 },
  });
}

export default function CartScreen() {
  const theme = useTheme();
  const router = useRouter();
  const dispatch = useDispatch<ShopDispatch>();
  const lines = useSelector((s: ShopState) => s.cart.lines);
  const total = useSelector(cartTotal);
  const { checkingOut, error } = useSelector((s: ShopState) => s.cart);

  const pay = async () => {
    if (!(await confirmWithBiometrics())) {
      console.warn('Checkout: biometric check failed');
      return;
    }
    const result = await dispatch(checkout());
    if (checkout.fulfilled.match(result)) {
      void notifyWhenReady(result.payload.id);
      router.replace({ pathname: '/shop/order/[id]', params: { id: String(result.payload.id) } });
    } else {
      console.error('Checkout failed', result.error);
    }
  };

  return (
    <ScrollView style={{ backgroundColor: theme.background }} contentContainerStyle={{ padding: 16, gap: 10 }}>
      {lines.length === 0 ? (
        <Text style={{ color: theme.textSecondary, textAlign: 'center', marginTop: 40, fontSize: 16 }}>{t('cart.empty')}</Text>
      ) : (
        <>
          <Text style={{ color: theme.textSecondary, fontSize: 13 }}>{t('cart.swipe')}</Text>
          {lines.map((line) => (
            <CartRow
              key={line.id}
              line={line}
              onQuantity={(quantity) => dispatch(quantityChanged({ id: line.id, quantity }))}
              onRemove={() => dispatch(removed(line.id))}
            />
          ))}
          <View style={{ flexDirection: 'row', justifyContent: 'space-between', alignItems: 'center', marginTop: 12 }}>
            <Text style={{ fontSize: 18, color: theme.text }}>{t('cart.total')}</Text>
            <PriceTag amount={total} size={22} />
          </View>
          {error ? <Text style={{ color: '#dc2626' }}>{error}</Text> : null}
          <Pressable accessibilityRole="button" disabled={checkingOut} onPress={pay} style={[shopStyles.primary, { opacity: checkingOut ? 0.6 : 1 }]}>
            {checkingOut ? <ActivityIndicator color="#ffffff" /> : <Text style={shopStyles.primaryText}>{t('cart.checkout')}</Text>}
          </Pressable>
        </>
      )}
    </ScrollView>
  );
}
