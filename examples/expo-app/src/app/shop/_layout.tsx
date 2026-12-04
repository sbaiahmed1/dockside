// The demo shop: a small grocery store that uses each thing Dockside can show.
import { QueryClientProvider } from '@tanstack/react-query';
import * as Notifications from 'expo-notifications';
import { useRouter } from 'expo-router';
import Stack from 'expo-router/js-stack';
import { useEffect } from 'react';
import { GestureHandlerRootView } from 'react-native-gesture-handler';
import { Provider } from 'react-redux';

import { SameHeader } from '@/components/same-header';
import { t } from '@/shop/i18n';
import { restored, shopQueryClient, shopStore } from '@/shop/state';
import { countLaunch, loadCart, markReady } from '@/shop/storage';
import '@/shop/dev-tools';

Notifications.setNotificationHandler({
  handleNotification: async () => ({ shouldShowBanner: true, shouldShowList: true, shouldPlaySound: false, shouldSetBadge: false }),
});

/** Opens the order a notification is about: one from checkout, or one sent from Dockside's Push tab with {"orderId": 1}. */
function useOrderNotifications() {
  const router = useRouter();
  useEffect(() => {
    const open = (data: unknown) => {
      const id = (data as { orderId?: string | number } | undefined)?.orderId;
      if (id != null) router.push({ pathname: '/shop/order/[id]', params: { id: String(id) } });
    };
    const received = Notifications.addNotificationReceivedListener((n) => {
      const id = (n.request.content.data as { orderId?: number } | undefined)?.orderId;
      if (id != null) markReady(Number(id));
      console.log('Notification received', n.request.content);
    });
    const tapped = Notifications.addNotificationResponseReceivedListener((r) => open(r.notification.request.content.data));
    return () => {
      received.remove();
      tapped.remove();
    };
  }, [router]);
}

export default function ShopLayout() {
  useEffect(() => {
    countLaunch();
    loadCart().then((lines) => shopStore.dispatch(restored(lines)));
  }, []);
  useOrderNotifications();
  return (
    <GestureHandlerRootView style={{ flex: 1 }}>
      <Provider store={shopStore}>
        <QueryClientProvider client={shopQueryClient}>
          {/* A JavaScript stack with a React header and the same transition on both platforms: the
              native header and modal sheet look different on iOS and Android. */}
          <Stack screenOptions={{ header: (props) => <SameHeader {...props} />, animation: 'slide_from_right', gestureEnabled: true }}>
            <Stack.Screen name="index" options={{ title: t('shop.title') }} />
            <Stack.Screen name="[id]" options={{ title: '' }} />
            <Stack.Screen name="cart" options={{ title: t('cart.title') }} />
            <Stack.Screen name="orders" options={{ title: t('orders.title') }} />
            <Stack.Screen name="order/[id]" options={{ title: '' }} />
            <Stack.Screen name="slow" options={{ title: 'Slow list' }} />
            <Stack.Screen name="crash" options={{ title: 'Crash' }} />
          </Stack>
        </QueryClientProvider>
      </Provider>
    </GestureHandlerRootView>
  );
}
