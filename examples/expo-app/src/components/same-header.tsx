// A header drawn by React, identical on iOS and Android (the native ones differ: a titled chevron
// on iOS, an arrow on Android), so a tap on one device lands on the same thing on the other.
import type { StackHeaderProps } from 'expo-router/js-stack';
import { Pressable, StyleSheet, Text, useColorScheme, View } from 'react-native';
import { useSafeAreaInsets } from 'react-native-safe-area-context';

import { Colors } from '@/constants/theme';

export function SameHeader({ navigation, options, route, back }: StackHeaderProps) {
  const insets = useSafeAreaInsets();
  const colors = Colors[useColorScheme() === 'dark' ? 'dark' : 'light'];
  const title = typeof options.headerTitle === 'string' ? options.headerTitle : (options.title ?? route.name);
  const right = options.headerRight?.({ tintColor: colors.text, canGoBack: !!back });
  return (
    <View style={[styles.bar, { paddingTop: insets.top, backgroundColor: colors.background, borderBottomColor: colors.backgroundSelected }]}>
      <View style={styles.side}>
        {back ? (
          <Pressable
            testID="header-back"
            accessibilityRole="button"
            accessibilityLabel="Back"
            hitSlop={12}
            onPress={() => navigation.goBack()}
            style={({ pressed }) => [styles.back, pressed && { opacity: 0.5 }]}>
            <Text style={[styles.backText, { color: colors.text }]}>‹ Back</Text>
          </Pressable>
        ) : null}
      </View>
      <Text numberOfLines={1} accessibilityRole="header" style={[styles.title, { color: colors.text }]}>
        {title}
      </Text>
      <View style={[styles.side, styles.right]}>{right}</View>
    </View>
  );
}

const styles = StyleSheet.create({
  bar: { flexDirection: 'row', alignItems: 'center', minHeight: 52, paddingHorizontal: 12, borderBottomWidth: StyleSheet.hairlineWidth },
  side: { width: 96, height: 52, justifyContent: 'center' },
  right: { alignItems: 'flex-end' },
  back: { paddingVertical: 8 },
  backText: { fontSize: 17, fontWeight: '500' },
  title: { flex: 1, textAlign: 'center', fontSize: 17, fontWeight: '600' },
});
