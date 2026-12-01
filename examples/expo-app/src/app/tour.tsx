// Every Dockside feature, grouped like the plugin's tool window, with what to do in this app to see
// it. Rows with a button trigger the thing to look at (a log, a failed request, a crash…).
import { Link, type Href } from 'expo-router';
import { Pressable, ScrollView, Text, View } from 'react-native';
import { useSafeAreaInsets } from 'react-native-safe-area-context';

import { useTheme } from '@/hooks/use-theme';
import { fetchMissing, fetchSlow, signIn } from '@/shop/api';
import { t } from '@/shop/i18n';
import { saveToken } from '@/shop/storage';

type Step = { feature: string; how: string; action?: { label: string; run: () => void }; href?: Href };

function logSamples() {
  console.log('Plain log with an object', { user: { id: 1, name: 'Ada' }, tags: ['vip', 'beta'] });
  console.info('Info: cart restored from AsyncStorage');
  console.warn('Warning: the API answered slowly (1.2 s)');
  console.error('Error: payment declined', new Error('card_declined'));
}

const SECTIONS: { title: string; steps: Step[] }[] = [
  {
    title: 'Device',
    steps: [
      { feature: 'Device in the IDE', how: 'Tap, scroll and type on the device panel. Rotate, Home, Back from the toolbar.' },
      { feature: 'URL bar', how: 'Type /shop/cart or open expoapp://shop/order/1 from the URL bar.', href: '/shop' },
      { feature: 'Device Settings', how: 'Dark mode, larger text, French or German, location (then 📍 in the shop), Face ID match/fail at checkout.' },
      { feature: 'Capture', how: 'Screenshot, Record, or Replay the last seconds after something went wrong.' },
      { feature: 'Mirror', how: '⋯ → Mirror to Another Device: drive an iPhone and an Android phone at once.' },
      { feature: 'Record Test', how: '⋯ → Record Test, search "egg", add to cart, stop: a Maestro flow. Run Test replays it.' },
    ],
  },
  {
    title: 'Inspect',
    steps: [
      { feature: 'Element inspector', how: 'Inspect, then click a product card: jump to ProductCard in components.tsx.', href: '/shop' },
      { feature: 'Styles', how: 'Inspect a card, change padding or colour in the Styles tab, see it live.' },
      { feature: 'Components', how: 'The React tree of the shop, with props and hooks.' },
      { feature: 'Accessibility', how: 'Audit the shop: the heart has no label, stock text has low contrast, +/− are too small.' },
      { feature: 'Previews', how: 'Open src/shop/components.tsx and run a preview() from the gutter.' },
      { feature: 'Design', how: 'Lay a mock-up over the screen and compare.' },
      { feature: 'Animations', how: 'Add to cart (the button bounces), swipe a cart line away, watch the list fade in.' },
      { feature: 'Overlays', how: 'Layout boxes, Re-renders while typing in the slow list, Touch Areas, Color Vision.' },
    ],
  },
  {
    title: 'Data',
    steps: [
      { feature: 'Logs', how: 'Clickable stack traces to the source.', action: { label: 'Log samples', run: logSamples } },
      { feature: 'Network', how: 'Products on launch, POST on checkout.', action: { label: 'Fail a request (404)', run: () => fetchMissing().catch((e) => console.error(String(e))) } },
      { feature: 'Network: slow request', how: 'See it in the waterfall.', action: { label: 'Slow request (3 s)', run: () => fetchSlow().catch(() => {}) } },
      { feature: 'State', how: 'Redux cart with diffs per action, the checkout thunk, Zustand favourites, Jotai currency, React Query products.', href: '/shop' },
      {
        feature: 'Storage',
        how: 'AsyncStorage cart and favourites, MMKV settings, secure token, SQLite orders (Database).',
        action: { label: 'Sign in (stores a token)', run: () => signIn().then((s) => saveToken(s.accessToken)).then(() => console.log('Signed in')) },
      },
      { feature: 'Crashes', how: 'A render error, symbolicated back to crash.tsx.', href: '/shop/crash' },
      {
        feature: 'Crashes: unhandled',
        how: 'An error thrown in a handler and a rejected promise.',
        action: {
          label: 'Throw',
          run: () => {
            void Promise.reject(new Error('Unhandled: coupon service unreachable'));
            throw new Error('Pressed the broken button');
          },
        },
      },
      { feature: 'Performance', how: 'Type in the slow list: frame drops and the slow component, named.', href: '/shop/slow' },
      { feature: 'Debugger', how: 'Breakpoint in checkout (src/shop/state.ts), then check out.' },
    ],
  },
  {
    title: 'Output',
    steps: [
      { feature: 'Metro, Build, Native Logs', how: 'Run or Rebuild from the device toolbar; output lands here.' },
    ],
  },
  {
    title: 'Ship',
    steps: [
      { feature: 'Release checks', how: 'Store checks, and a security scan of the bundle.' },
      { feature: 'Bundle', how: 'What makes the JS bundle big, by package.' },
      { feature: 'EAS', how: 'Builds and updates on Expo Application Services.' },
      { feature: 'New Arch', how: 'Which libraries are ready for the New Architecture.' },
      { feature: 'Localization', how: 'src/shop/locales: German misses cart.empty, tour.subtitle is not translated.' },
      { feature: 'Push & Links', how: 'Send a push with {"orderId": 1}: the app opens order 1. Or open expoapp://shop/order/1.' },
    ],
  },
];

export default function TourScreen() {
  const theme = useTheme();
  const insets = useSafeAreaInsets();
  return (
    <ScrollView style={{ backgroundColor: theme.background }} contentContainerStyle={{ padding: 20, paddingTop: insets.top + 16, paddingBottom: insets.bottom + 100, gap: 22 }}>
      <View style={{ gap: 6 }}>
        <Text accessibilityRole="header" style={{ fontSize: 32, fontWeight: '700', color: theme.text }}>{t('tour.title')}</Text>
        <Text style={{ fontSize: 15, color: theme.textSecondary }}>{t('tour.subtitle')}</Text>
      </View>
      {SECTIONS.map((section) => (
        <View key={section.title} style={{ gap: 8 }}>
          <Text accessibilityRole="header" style={{ fontSize: 13, fontWeight: '600', letterSpacing: 1, color: theme.textSecondary }}>{section.title.toUpperCase()}</Text>
          <View style={{ borderRadius: 14, backgroundColor: theme.backgroundElement, overflow: 'hidden' }}>
            {section.steps.map((step, i) => (
              <View key={step.feature} style={{ padding: 14, gap: 6, borderTopWidth: i === 0 ? 0 : 1, borderColor: theme.backgroundSelected }}>
                <Text style={{ fontSize: 16, fontWeight: '600', color: theme.text }}>{step.feature}</Text>
                <Text style={{ fontSize: 14, lineHeight: 19, color: theme.textSecondary }}>{step.how}</Text>
                <View style={{ flexDirection: 'row', gap: 8, flexWrap: 'wrap' }}>
                  {step.action ? (
                    <Pressable accessibilityRole="button" onPress={step.action.run} style={{ paddingVertical: 8, paddingHorizontal: 12, borderRadius: 10, backgroundColor: '#1d4ed8' }}>
                      <Text style={{ color: '#ffffff', fontSize: 14, fontWeight: '600' }}>{step.action.label}</Text>
                    </Pressable>
                  ) : null}
                  {step.href ? (
                    <Link href={step.href} style={{ paddingVertical: 8, paddingHorizontal: 12, borderRadius: 10, overflow: 'hidden', backgroundColor: theme.backgroundSelected, color: theme.text, fontSize: 14, fontWeight: '600' }}>
                      Open
                    </Link>
                  ) : null}
                </View>
              </View>
            ))}
          </View>
        </View>
      ))}
    </ScrollView>
  );
}
