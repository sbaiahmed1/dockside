// The shop's building blocks. Each has a preview() below, so the Previews tab can show it alone.
import { Image } from 'expo-image';
import { useAtomValue } from 'jotai';
import { Pressable, StyleSheet, Text, View } from 'react-native';
import { Gesture, GestureDetector } from 'react-native-gesture-handler';
import Animated, { FadeInDown, FadeOut, LinearTransition, useAnimatedStyle, useSharedValue, withSequence, withSpring, withTiming } from 'react-native-reanimated';
import { scheduleOnRN } from 'react-native-worklets';
import { preview } from '@dockside/preview';

import { useTheme } from '@/hooks/use-theme';

import type { CartLine, Product } from './api';
import { money, t } from './i18n';
import { currencyAtom } from './state';

const SAMPLE: Product = { id: 16, title: 'Apple', price: 1.99, description: 'Fresh and crisp apples.', thumbnail: 'https://cdn.dummyjson.com/product-images/groceries/apple/thumbnail.webp', rating: 4.2, stock: 4 };

export function PriceTag({ amount, size = 16 }: { amount: number; size?: number }) {
  const currency = useAtomValue(currencyAtom);
  const theme = useTheme();
  return <Text style={{ fontSize: size, fontWeight: '600', color: theme.text, fontVariant: ['tabular-nums'] }}>{money(amount, currency)}</Text>;
}

export function Thumbnail({ uri, size }: { uri: string; size: number }) {
  const theme = useTheme();
  return (
    <View style={{ width: size, height: size, borderRadius: 12, backgroundColor: theme.backgroundElement, overflow: 'hidden' }}>
      {uri ? <Image source={{ uri }} style={{ width: size, height: size }} contentFit="cover" transition={150} /> : null}
    </View>
  );
}

/** A product in the list. The heart has no accessibility label: the audit flags it (on purpose). */
export function ProductCard({ product, favourite, index = 0, onPress, onFavourite }: { product: Product; favourite: boolean; index?: number; onPress?: () => void; onFavourite?: () => void }) {
  const theme = useTheme();
  const low = product.stock < 5;
  return (
    <Animated.View entering={FadeInDown.delay(index * 40)} layout={LinearTransition}>
      <Pressable onPress={onPress} accessibilityRole="button" accessibilityLabel={product.title} style={({ pressed }) => [styles.card, { backgroundColor: theme.backgroundElement, opacity: pressed ? 0.7 : 1 }]}>
        <Thumbnail uri={product.thumbnail} size={64} />
        <View style={{ flex: 1, gap: 4 }}>
          <Text style={{ fontSize: 17, fontWeight: '600', color: theme.text }} numberOfLines={1}>{product.title}</Text>
          {/* Low contrast on purpose: light grey on the light card. */}
          <Text style={{ fontSize: 13, color: low ? '#dc2626' : '#b8bcc4' }}>{low ? t('shop.lowStock', { count: product.stock }) : t('shop.inStock', { count: product.stock })}</Text>
          <PriceTag amount={product.price} />
        </View>
        <Pressable onPress={onFavourite} hitSlop={4} style={styles.heart}>
          <Text style={{ fontSize: 20 }}>{favourite ? '♥' : '♡'}</Text>
        </Pressable>
      </Pressable>
    </Animated.View>
  );
}

/** The add button, which bounces when pressed (Reanimated: see it in the Animations tab). */
export function AddButton({ onPress }: { onPress: () => void }) {
  const scale = useSharedValue(1);
  const bounce = useAnimatedStyle(() => ({ transform: [{ scale: scale.value }] }));
  return (
    <Animated.View style={bounce}>
      <Pressable
        accessibilityRole="button"
        onPress={() => {
          scale.set(withSequence(withTiming(0.9, { duration: 80 }), withSpring(1, { damping: 6, stiffness: 300 })));
          onPress();
        }}
        style={styles.primary}>
        <Text style={styles.primaryText}>{t('shop.add')}</Text>
      </Pressable>
    </Animated.View>
  );
}

/** + and − buttons. Only 28 pt: smaller than the 44 pt the audit asks for (on purpose). */
export function QuantityStepper({ value, onChange }: { value: number; onChange: (value: number) => void }) {
  const theme = useTheme();
  return (
    <View style={{ flexDirection: 'row', alignItems: 'center', gap: 10 }}>
      <Pressable accessibilityRole="button" accessibilityLabel="Less" onPress={() => onChange(value - 1)} style={[styles.step, { borderColor: theme.textSecondary }]}>
        <Text style={{ color: theme.text, fontSize: 16 }}>−</Text>
      </Pressable>
      <Text style={{ color: theme.text, fontSize: 16, minWidth: 18, textAlign: 'center' }}>{value}</Text>
      <Pressable accessibilityRole="button" accessibilityLabel="More" onPress={() => onChange(value + 1)} style={[styles.step, { borderColor: theme.textSecondary }]}>
        <Text style={{ color: theme.text, fontSize: 16 }}>+</Text>
      </Pressable>
    </View>
  );
}

/** A cart line: swipe it left to remove it (Gesture Handler + Reanimated). */
export function CartRow({ line, onQuantity, onRemove }: { line: CartLine; onQuantity: (quantity: number) => void; onRemove: () => void }) {
  const theme = useTheme();
  const x = useSharedValue(0);
  const pan = Gesture.Pan()
    .activeOffsetX([-12, 12])
    .onUpdate((e) => {
      x.value = Math.min(0, e.translationX);
    })
    .onEnd(() => {
      if (x.value < -120) {
        x.value = withTiming(-500, { duration: 180 });
        scheduleOnRN(onRemove);
      } else {
        x.value = withSpring(0);
      }
    });
  const slide = useAnimatedStyle(() => ({ transform: [{ translateX: x.value }] }));
  return (
    <Animated.View exiting={FadeOut} layout={LinearTransition} style={{ backgroundColor: '#dc2626', borderRadius: 14 }}>
      <GestureDetector gesture={pan}>
        <Animated.View style={[styles.card, { backgroundColor: theme.backgroundElement }, slide]}>
          <Thumbnail uri={line.thumbnail} size={48} />
          <View style={{ flex: 1, gap: 4 }}>
            <Text style={{ fontSize: 16, fontWeight: '600', color: theme.text }} numberOfLines={1}>{line.title}</Text>
            <PriceTag amount={line.price * line.quantity} size={14} />
          </View>
          <QuantityStepper value={line.quantity} onChange={onQuantity} />
        </Animated.View>
      </GestureDetector>
    </Animated.View>
  );
}

const styles = StyleSheet.create({
  card: { flexDirection: 'row', alignItems: 'center', gap: 12, padding: 12, borderRadius: 14 },
  heart: { padding: 6 },
  primary: { height: 50, borderRadius: 14, backgroundColor: '#1d4ed8', alignItems: 'center', justifyContent: 'center', paddingHorizontal: 20 },
  primaryText: { color: '#ffffff', fontSize: 17, fontWeight: '600' },
  step: { width: 28, height: 28, borderRadius: 14, borderWidth: 1, alignItems: 'center', justifyContent: 'center' },
});

export const shopStyles = styles;

preview(<ProductCard product={SAMPLE} favourite={false} />);
preview(<ProductCard product={{ ...SAMPLE, stock: 40, title: 'Cucumber' }} favourite />);
preview(<PriceTag amount={12.99} size={28} />);
preview(<AddButton onPress={() => {}} />);
preview(<QuantityStepper value={2} onChange={() => {}} />);
