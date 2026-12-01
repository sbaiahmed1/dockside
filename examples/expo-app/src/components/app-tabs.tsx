// Tabs drawn by React, identical on iOS and Android (native tab bars differ by platform), so a tap
// on one device lands on the same tab on the other.
import type { BottomTabBarProps } from 'expo-router/js-tabs';
import Tabs from 'expo-router/js-tabs';
import { Image, type ImageSourcePropType, Pressable, StyleSheet, Text, useColorScheme, View } from 'react-native';
import { useSafeAreaInsets } from 'react-native-safe-area-context';

import { Colors } from '@/constants/theme';

const TABS: Record<string, { label: string; icon: ImageSourcePropType | string }> = {
  index: { label: 'Home', icon: require('@/assets/images/tabIcons/home.png') },
  explore: { label: 'Explore', icon: require('@/assets/images/tabIcons/explore.png') },
  shop: { label: 'Shop', icon: '🛍' },
  tour: { label: 'Tour', icon: '✨' },
};

function SameTabBar({ state, navigateToTab }: BottomTabBarProps) {
  const insets = useSafeAreaInsets();
  const colors = Colors[useColorScheme() === 'dark' ? 'dark' : 'light'];
  return (
    <View style={[styles.bar, { paddingBottom: Math.max(insets.bottom, 8), backgroundColor: colors.background, borderTopColor: colors.backgroundSelected }]}>
      {state.routes.map((route, index) => {
        const tab = TABS[route.name];
        if (!tab) return null;
        const focused = state.index === index;
        const tint = focused ? colors.text : colors.textSecondary;
        const open = () => {
          if (!focused) navigateToTab(route.key);
        };
        return (
          <Pressable
            key={route.key}
            testID={`tab-${route.name}`}
            accessibilityRole="tab"
            accessibilityState={{ selected: focused }}
            accessibilityLabel={tab.label}
            onPress={open}
            style={[styles.tab, focused && { backgroundColor: colors.backgroundElement }]}>
            {typeof tab.icon === 'string' ? (
              <Text style={styles.emoji}>{tab.icon}</Text>
            ) : (
              <Image source={tab.icon} style={[styles.icon, { tintColor: tint }]} />
            )}
            <Text style={[styles.label, { color: tint }]}>{tab.label}</Text>
          </Pressable>
        );
      })}
    </View>
  );
}

export default function AppTabs() {
  return (
    <Tabs tabBar={(props) => <SameTabBar {...props} />} screenOptions={{ headerShown: false, animation: 'none' }}>
      <Tabs.Screen name="index" />
      <Tabs.Screen name="explore" />
      <Tabs.Screen name="shop" />
      <Tabs.Screen name="tour" />
      {/* Lab screens for Dockside's tests, opened by path. Ordinary tabs on purpose: Expo Router
          redirects a hidden tab (href: null) to the first one. The bar above draws only the four main tabs. */}
      <Tabs.Screen name="a11y-lab" />
      <Tabs.Screen name="dev-lab" />
    </Tabs>
  );
}

const styles = StyleSheet.create({
  bar: { flexDirection: 'row', paddingTop: 6, paddingHorizontal: 8, borderTopWidth: StyleSheet.hairlineWidth },
  tab: { flex: 1, alignItems: 'center', paddingVertical: 6, borderRadius: 12, marginHorizontal: 4 },
  icon: { width: 24, height: 24 },
  emoji: { fontSize: 20, lineHeight: 24 },
  label: { fontSize: 12, marginTop: 2, fontWeight: '500' },
});
