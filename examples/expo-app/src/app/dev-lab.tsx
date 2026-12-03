// Screens used by Dockside's feature tests (performance, storage, state, network…), opened as previews.
import { memo, useEffect, useState } from 'react';
import AsyncStorage from '@react-native-async-storage/async-storage';
import { QueryClientProvider, useQuery } from '@tanstack/react-query';
import { getLocales } from 'expo-localization';
import * as Notifications from 'expo-notifications';
import * as SecureStore from 'expo-secure-store';
import * as SQLite from 'expo-sqlite';
import { getDefaultStore, useAtomValue } from 'jotai';
import { Pressable, StyleSheet, Text, TextInput, useColorScheme, View } from 'react-native';
import { GestureDetector, GestureHandlerRootView, Gesture, usePanGesture } from 'react-native-gesture-handler';
import { createMMKV } from 'react-native-mmkv';
import Animated, { Easing, useAnimatedStyle, useSharedValue, withRepeat, withTiming } from 'react-native-reanimated';
import { Provider as ReduxProvider, useSelector } from 'react-redux';

import { t } from '@/lab/i18n';
import { increment, queryClient, reduxStore, themeAtom, useCartStore } from '@/lab/state';
import { preview } from '@dockside/preview';

/** Blocks the JS thread for about [ms] milliseconds. */
function busy(ms: number) {
  const end = Date.now() + ms;
  while (Date.now() < end) {
    // spin
  }
}

/** A list that takes 120 ms to render: every render drops several frames. */
function SlowList({ tick }: { tick: number }) {
  busy(120);
  return <Text style={{ fontSize: 16, color: '#000000' }}>Rendered {tick} times</Text>;
}

/** Re-renders SlowList every 1.5 s: the performance monitor shows the drops and names SlowList. */
export function PerfLab() {
  const [tick, setTick] = useState(0);
  useEffect(() => {
    const timer = setInterval(() => setTick((v) => v + 1), 1500);
    return () => clearInterval(timer);
  }, []);
  return (
    <View style={{ flex: 1, alignSelf: 'stretch', backgroundColor: '#ffffff', paddingTop: 120, paddingHorizontal: 24, gap: 16 }}>
      <Text accessibilityRole="header" style={{ fontSize: 24, fontWeight: 'bold', color: '#000000' }}>Performance</Text>
      <SlowList tick={tick} />
    </View>
  );
}

/** Shows its count: renders because its count prop changes. */
function Counter({ count }: { count: number }) {
  return <Text style={{ fontSize: 16, color: '#000000' }}>Count {count}</Text>;
}

/** Gets a style object made again on each render (same values): renders for nothing. */
function Label({ style }: { style: { fontSize: number } }) {
  return <Text style={[style, { color: '#000000' }]}>Label</Text>;
}

/** Memoized with no props: does not render again. */
const Footer = memo(function Footer() {
  return <Text style={{ fontSize: 12, color: '#000000' }}>Footer</Text>;
});

/** Keeps its own clock: renders because of its state hook. */
function Clock() {
  const [now, setNow] = useState(0);
  useEffect(() => {
    const timer = setInterval(() => setNow((v) => v + 1), 700);
    return () => clearInterval(timer);
  }, []);
  return <Text style={{ fontSize: 16, color: '#000000' }}>Clock {now}</Text>;
}

/**
 * Re-renders every second: the profiler tells why each child rendered. Left out of the React
 * Compiler ('use no memo'), which would otherwise keep Label's style object.
 */
export function ProfileLab() {
  'use no memo';
  const [count, setCount] = useState(0);
  useEffect(() => {
    const timer = setInterval(() => setCount((v) => v + 1), 1000);
    return () => clearInterval(timer);
  }, []);
  return (
    <View style={{ flex: 1, alignSelf: 'stretch', backgroundColor: '#ffffff', paddingTop: 120, paddingHorizontal: 24, gap: 16 }}>
      <Counter count={count} />
      <Label style={{ fontSize: 16 + (count % 1) }} />
      <Clock />
      <Footer />
    </View>
  );
}

/** One item of the data LeakLab keeps by mistake. */
class LeakedItem {
  constructor(public index: number, public payload = 'x'.repeat(32)) {}
}

/** Listeners added on each mount and never removed: they keep their items alive forever. */
const leakedListeners: (() => number)[] = [];

/** memory leak: every mount adds a listener holding 500 items, and unmounting does not remove it. */
export function LeakLab() {
  useEffect(() => {
    const items = Array.from({ length: 500 }, (_, i) => new LeakedItem(i));
    leakedListeners.push(() => items.length);
    // Missing: return () => remove the listener.
  }, []);
  return (
    <View style={{ flex: 1, alignSelf: 'stretch', backgroundColor: '#ffffff', paddingTop: 120, paddingHorizontal: 24 }}>
      <Text style={{ fontSize: 16, color: '#000000' }}>Listeners: {leakedListeners.length}</Text>
    </View>
  );
}

/** Writes known data to each storage, for the Storage tab. */
export function StorageLab() {
  const [done, setDone] = useState('Writing…');
  useEffect(() => {
    (async () => {
      await AsyncStorage.setItem('user', JSON.stringify({ name: 'Ada', plan: 'pro' }));
      await AsyncStorage.setItem('theme', 'light');
      const mmkv = createMMKV();
      mmkv.set('launches', 3);
      mmkv.set('onboarded', true);
      mmkv.set('locale', 'en-GB');
      createMMKV({ id: 'cache' }).set('feed', '[1,2,3]');
      await SecureStore.setItemAsync('token', 'secret-123');
      const db = SQLite.openDatabaseSync('lab.db');
      db.execSync('CREATE TABLE IF NOT EXISTS notes (id INTEGER PRIMARY KEY, text TEXT); DELETE FROM notes;');
      db.runSync('INSERT INTO notes (text) VALUES (?), (?)', 'Buy milk', 'Call Ada');
      setDone('Written');
    })();
  }, []);
  return (
    <View style={{ flex: 1, alignSelf: 'stretch', backgroundColor: '#ffffff', paddingTop: 120, paddingHorizontal: 24 }}>
      <Text style={{ fontSize: 16, color: '#000000' }}>Storage: {done}</Text>
    </View>
  );
}

function StateView() {
  const items = useCartStore((s) => s.items);
  const count = useSelector((s: ReturnType<typeof reduxStore.getState>) => s.counter.value);
  const theme = useAtomValue(themeAtom);
  const profile = useQuery({ queryKey: ['profile'], queryFn: async () => ({ name: 'Ada', plan: 'pro' }) });
  return (
    <Text style={{ fontSize: 16, color: '#000000' }}>
      Cart {items} · Counter {count} · Theme {theme} · Profile {profile.data?.name ?? '…'}
    </Text>
  );
}

/** Changes each store three times, 0.5 s apart, for the State tab. */
export function StateLab() {
  useEffect(() => {
    let n = 0;
    const timer = setInterval(() => {
      useCartStore.getState().add();
      reduxStore.dispatch(increment());
      getDefaultStore().set(themeAtom, n % 2 === 0 ? 'dark' : 'light');
      if (++n === 3) clearInterval(timer);
    }, 500);
    return () => clearInterval(timer);
  }, []);
  return (
    <ReduxProvider store={reduxStore}>
      <QueryClientProvider client={queryClient}>
        <View style={{ flex: 1, alignSelf: 'stretch', backgroundColor: '#ffffff', paddingTop: 120, paddingHorizontal: 24 }}>
          <StateView />
        </View>
      </QueryClientProvider>
    </ReduxProvider>
  );
}

/** A card styled with StyleSheet and a title with an inline style, for the Styles tab. */
export function StyleLab() {
  return (
    <View style={{ flex: 1, alignSelf: 'stretch', backgroundColor: '#ffffff', paddingTop: 120, paddingHorizontal: 24 }}>
      <View accessible accessibilityLabel="Card" style={styles.card}>
        <Text style={{ fontSize: 16, color: '#000000' }}>Card title</Text>
      </View>
    </View>
  );
}

const styles = StyleSheet.create({
  card: { padding: 12, height: 160, backgroundColor: '#eeeeee' },
});

/** A card that follows the system appearance, with props for the preview controls. */
export function ThemeCard({ title, count, highlighted }: { title: string; count: number; highlighted: boolean }) {
  const dark = useColorScheme() === 'dark';
  return (
    <View style={{ flex: 1, alignSelf: 'stretch', backgroundColor: dark ? '#111827' : '#ffffff', paddingTop: 120, paddingHorizontal: 24 }}>
      <View style={{ padding: 16, backgroundColor: highlighted ? (dark ? '#1e3a8a' : '#dbeafe') : dark ? '#1f2937' : '#f3f4f6' }}>
        <Text accessibilityRole="header" style={{ fontSize: 22, fontWeight: 'bold', color: dark ? '#f9fafb' : '#111827' }}>{title}</Text>
        <Text style={{ fontSize: 16, color: dark ? '#d1d5db' : '#374151', marginTop: 8 }}>{count} items in your plan, renewed every month with priority support.</Text>
      </View>
    </View>
  );
}

/** A form for recorded tests: type a name, save, see it confirmed. */
export function FormLab() {
  const [name, setName] = useState('');
  const [saved, setSaved] = useState<string | null>(null);
  return (
    <View style={{ flex: 1, alignSelf: 'stretch', backgroundColor: '#ffffff', paddingTop: 120, paddingHorizontal: 24, gap: 16 }}>
      <TextInput
        testID="name-field"
        accessibilityLabel="Name"
        placeholder="Your name"
        value={name}
        onChangeText={setName}
        style={{ height: 44, borderWidth: 1, borderColor: '#6b7280', paddingHorizontal: 8, color: '#000000' }}
      />
      <Pressable accessibilityRole="button" onPress={() => setSaved(name)} style={{ height: 48, justifyContent: 'center', alignItems: 'center', backgroundColor: '#1d4ed8' }}>
        <Text style={{ color: '#ffffff', fontSize: 16 }}>Save</Text>
      </Pressable>
      {saved !== null && <Text style={{ fontSize: 16, color: '#000000' }}>Saved: {saved}</Text>}
    </View>
  );
}

Notifications.setNotificationHandler({
  handleNotification: async () => ({ shouldShowBanner: true, shouldShowList: true, shouldPlaySound: false, shouldSetBadge: false }),
});

/** Shows the last notification the app received (pushes sent from the IDE). */
export function NotifyLab() {
  const [last, setLast] = useState('none');
  useEffect(() => {
    const subscription = Notifications.addNotificationReceivedListener((n) => {
      const data = n.request.content.data as { orderId?: string } | undefined;
      setLast(`${n.request.content.title} #${data?.orderId ?? '?'}`);
    });
    return () => subscription.remove();
  }, []);
  return (
    <View style={{ flex: 1, alignSelf: 'stretch', backgroundColor: '#ffffff', paddingTop: 120, paddingHorizontal: 24 }}>
      <Text style={{ fontSize: 16, color: '#000000' }}>Received: {last}</Text>
    </View>
  );
}

const GREETINGS: Record<string, string> = { en: 'Good morning', fr: 'Bonjour', de: 'Guten Morgen', es: 'Buenos días' };

/** A translated greeting, a text left in English, and a button that is too narrow for longer words. */
export function LocaleLab() {
  const language = getLocales()[0]?.languageCode ?? 'en';
  return (
    <View style={{ flex: 1, alignSelf: 'stretch', backgroundColor: '#ffffff', paddingTop: 120, paddingHorizontal: 24, gap: 16 }}>
      <Text style={{ fontSize: 20, color: '#000000' }}>{GREETINGS[language] ?? GREETINGS.en}</Text>
      {/* Not translated. */}
      <Text style={{ fontSize: 16, color: '#000000' }}>Settings</Text>
      {/* Too narrow for longer translations. */}
      <View style={{ width: 80, height: 24, overflow: 'hidden', backgroundColor: '#e5e7eb', justifyContent: 'center' }}>
        <Text style={{ fontSize: 16, color: '#000000' }}>Continue</Text>
      </View>
    </View>
  );
}

/** Boxes with margin, padding, a border and a row of children with a gap, for the Layout overlay. */
export function BoxLab() {
  return (
    <View style={{ flex: 1, alignSelf: 'stretch', backgroundColor: '#ffffff', paddingTop: 120, paddingHorizontal: 24 }}>
      <View accessible accessibilityLabel="Row" style={{ flexDirection: 'row', gap: 12, padding: 16, margin: 8, borderWidth: 2, borderColor: '#1d4ed8', backgroundColor: '#eff6ff' }}>
        <View style={{ width: 60, height: 60, backgroundColor: '#93c5fd' }} />
        <View style={{ width: 60, height: 60, backgroundColor: '#60a5fa' }} />
        <View style={{ width: 60, height: 60, backgroundColor: '#3b82f6' }} />
      </View>
    </View>
  );
}

/** A box that keeps turning (Reanimated), a pan area and a tap area (Gesture Handler) and a small button with hitSlop. */
export function AnimationLab() {
  const turn = useSharedValue(0);
  useEffect(() => {
    turn.value = withRepeat(withTiming(360, { duration: 2000, easing: Easing.linear }), -1);
  }, [turn]);
  const spinning = useAnimatedStyle(() => ({ transform: [{ rotateZ: `${turn.value}deg` }] }));
  const pan = usePanGesture({ hitSlop: 20 });
  const tap = Gesture.Tap();
  return (
    <GestureHandlerRootView style={{ flex: 1, alignSelf: 'stretch', backgroundColor: '#ffffff', paddingTop: 120, paddingHorizontal: 24, gap: 32 }}>
      <Animated.View accessible accessibilityLabel="Spinner" style={[{ width: 100, height: 100, backgroundColor: '#f97316' }, spinning]}>
        <View style={{ width: 20, height: 20, backgroundColor: '#111827' }} />
      </Animated.View>
      <GestureDetector gesture={pan}>
        <View accessibilityLabel="Pan area" style={{ height: 80, backgroundColor: '#dcfce7' }} />
      </GestureDetector>
      <GestureDetector gesture={tap}>
        <View accessibilityLabel="Tap area" style={{ height: 60, backgroundColor: '#fef9c3' }} />
      </GestureDetector>
      <Pressable accessibilityRole="button" accessibilityLabel="Small" hitSlop={12} onPress={() => {}} style={{ width: 24, height: 24, backgroundColor: '#1d4ed8' }} />
    </GestureHandlerRootView>
  );
}

// AWS's documentation example key (not a real one): the Release tab's security check finds it in the bundle.
const DEMO_AWS_KEY = 'AKIAIOSFODNN7EXAMPLE';

/** A key written in the app's code, for the security check. */
export function SecurityLab() {
  return (
    <View style={{ flex: 1, alignSelf: 'stretch', backgroundColor: '#ffffff', paddingTop: 120, paddingHorizontal: 24 }}>
      <Text>Key ending {DEMO_AWS_KEY.slice(-4)}</Text>
    </View>
  );
}

/** Texts from the lab's catalog (src/lab/i18n), and one written in the code: for the Translations view. */
export function TranslationLab() {
  return (
    <View style={{ flex: 1, alignSelf: 'stretch', backgroundColor: '#ffffff', paddingTop: 120, paddingHorizontal: 24, gap: 12 }}>
      <Text style={{ fontSize: 22, color: '#000000' }}>{t('lab.title')}</Text>
      <Text style={{ color: '#000000' }}>{t('lab.greeting', { name: 'Ada' })}</Text>
      <Text style={{ color: '#000000' }}>{t('lab.items', { count: 3 })}</Text>
      <Text style={{ color: '#000000' }}>{t('lab.save')}</Text>
      <Text style={{ color: '#000000' }}>Written in the code</Text>
    </View>
  );
}

preview(<TranslationLab />);
preview(<SecurityLab />);
preview(<BoxLab />);
preview(<AnimationLab />);
preview(<PerfLab />);
preview(<LocaleLab />);
preview(<NotifyLab />);
preview(<FormLab />);
preview(<ThemeCard title="Plan" count={3} highlighted />);
preview(<StyleLab />);
preview(<StateLab />);
preview(<StorageLab />);
preview(<LeakLab />);
preview(<ProfileLab />);

export default function DevLabRoute() {
  return <PerfLab />;
}
