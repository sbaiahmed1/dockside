// A screen with known accessibility defects, used by Dockside's accessibility tests (opened as a
// preview). Every block below is wrong on purpose; the comments say what the audit should report.
import { useVideoPlayer, VideoView } from 'expo-video';
import { type ComponentRef, useEffect, useRef, useState } from 'react';
import { AccessibilityInfo, Animated, Image, ImageBackground, PanResponder, Pressable, ScrollView, Text, TextInput, View } from 'react-native';
import { preview } from '@dockside/preview';

export function AccessibilityLab({ overlay = false }: { overlay?: boolean }) {
  const [status, setStatus] = useState('Loading…');
  const [pan] = useState(() => PanResponder.create({ onMoveShouldSetPanResponder: () => true }));
  const [pulse] = useState(() => new Animated.Value(1));
  const [slide] = useState(() => new Animated.Value(0));
  const reduceMotion = useReduceMotion();
  const player = useVideoPlayer(require('@/assets/videos/lab.mp4'), (p) => {
    p.loop = true;
    p.muted = true;
    p.play();
  });

  useEffect(() => {
    // moving-content: pulses forever (native driver, so only the screen shows it), with no pause.
    const loop = Animated.loop(
      Animated.sequence([
        Animated.timing(pulse, { toValue: 0.2, duration: 600, useNativeDriver: true }),
        Animated.timing(pulse, { toValue: 1, duration: 600, useNativeDriver: true }),
      ]),
    );
    loop.start();
    return () => loop.stop();
  }, [pulse]);

  useEffect(() => {
    // No issue: also loops, but stops when Reduce Motion is on.
    if (reduceMotion) {
      slide.setValue(0);
      return;
    }
    const loop = Animated.loop(
      Animated.sequence([
        Animated.timing(slide, { toValue: 1, duration: 700, useNativeDriver: true }),
        Animated.timing(slide, { toValue: 0, duration: 700, useNativeDriver: true }),
      ]),
    );
    loop.start();
    return () => loop.stop();
  }, [slide, reduceMotion]);

  useEffect(() => {
    // status-not-announced: the result appears without a live region.
    const timer = setTimeout(() => setStatus('Loaded 3 items'), 1000);
    return () => clearTimeout(timer);
  }, []);

  return (
    <View style={{ flex: 1, backgroundColor: '#ffffff' }}>
      <ScrollView contentContainerStyle={{ padding: 24, paddingTop: 80, gap: 20 }}>
        <View style={{ flexDirection: 'row', gap: 16 }}>
          {/* moving-content, and reduce-motion: keeps pulsing with Reduce Motion on. */}
          <Animated.View style={{ width: 120, height: 90, backgroundColor: '#7c3aed', opacity: pulse }} />
          {/* video-captions: no subtitle track. Its native controls can pause it: not moving-content. */}
          <VideoView player={player} style={{ width: 160, height: 90 }} />
        </View>

        {/* moving-content only: it stops with Reduce Motion on. */}
        <View style={{ height: 24, backgroundColor: '#f3f4f6' }}>
          <Animated.View
            style={{ width: 80, height: 24, backgroundColor: '#059669', transform: [{ translateX: slide.interpolate({ inputRange: [0, 1], outputRange: [0, 220] }) }] }}
          />
        </View>

        {/* inline-link (Android): a tappable span with the button role. TalkBack only exposes link
            spans; VoiceOver exposes link and button spans. */}
        <Text style={{ fontSize: 16, color: '#000000' }}>
          By continuing you accept the{' '}
          <Text style={{ color: '#0645ad' }} accessibilityRole="button" onPress={() => {}}>
            terms of use
          </Text>
          .
        </Text>

        {/* touch-only: responds to touch through raw responder props, not accessible. */}
        <View
          onStartShouldSetResponder={() => true}
          onResponderRelease={() => setStatus('Tapped')}
          style={{ height: 48, backgroundColor: '#1d4ed8', justifyContent: 'center', paddingHorizontal: 16 }}>
          <Text style={{ color: '#ffffff', fontSize: 16 }}>Tap area</Text>
        </View>

        {/* gesture-only: a drag handler without accessibilityActions. */}
        <View {...pan.panHandlers} style={{ height: 48, backgroundColor: '#e5e7eb', justifyContent: 'center', paddingHorizontal: 16 }}>
          <Text style={{ color: '#000000', fontSize: 16 }}>Swipe to delete</Text>
        </View>

        {/* No issue: an icon button named by its icon's label. */}
        <Pressable accessibilityRole="button" onPress={() => {}} style={{ width: 48, height: 48 }}>
          <Image source={require('@/assets/images/icon.png')} accessibilityLabel="Settings" style={{ width: 48, height: 48 }} />
        </Pressable>

        <Text style={{ fontSize: 16, color: '#000000' }}>{status}</Text>

        {/* input-purpose: an email field without autoComplete / textContentType. */}
        <TextInput accessibilityLabel="Email" keyboardType="email-address" style={field('#6b7280')} />

        {/* error-colour-only: the red border is the only sign of the error. */}
        <TextInput accessibilityLabel="Password" secureTextEntry autoComplete="current-password" style={field('#dc2626')} />

        {/* error-not-announced: the error text is not in the field's hint or a live region. */}
        <View>
          <TextInput accessibilityLabel="Name" autoComplete="name" style={field('#dc2626')} />
          <Text style={{ color: '#dc2626', fontSize: 14, marginTop: 4 }}>Name is required</Text>
        </View>
      </ScrollView>

      {/* overlay-not-modal: covers the screen, but what is behind is still read. */}
      {overlay && (
        <View style={{ position: 'absolute', top: 0, left: 0, right: 0, bottom: 0, backgroundColor: 'rgba(0,0,0,0.5)', justifyContent: 'center', alignItems: 'center' }}>
          <Pressable accessibilityRole="button" accessibilityLabel="Close dialog" onPress={() => {}} style={{ backgroundColor: '#ffffff', padding: 16 }}>
            <Text style={{ color: '#000000', fontSize: 16 }}>Close dialog</Text>
          </Pressable>
        </View>
      )}
    </View>
  );
}

/** The system's Reduce Motion setting (iOS) / Remove animations (Android). */
function useReduceMotion() {
  const [on, setOn] = useState(false);
  useEffect(() => {
    AccessibilityInfo.isReduceMotionEnabled().then(setOn);
    const subscription = AccessibilityInfo.addEventListener('reduceMotionChanged', setOn);
    return () => subscription.remove();
  }, []);
  return on;
}

/**
 * flashing: a large block that flashes five times a second. Kept out of the lab screen and only
 * shown in its own preview (photosensitivity).
 */
export function FlashingLab() {
  const [on, setOn] = useState(false);
  useEffect(() => {
    const timer = setInterval(() => setOn((v) => !v), 100);
    return () => clearInterval(timer);
  }, []);
  return (
    <View style={{ flex: 1, backgroundColor: '#ffffff', paddingTop: 120, alignItems: 'center' }}>
      <Text style={{ fontSize: 16, color: '#000000', marginBottom: 16 }}>Flashing test</Text>
      <View accessible accessibilityLabel="Flashing block" style={{ width: 200, height: 160, backgroundColor: on ? '#ffffff' : '#111111', borderWidth: 1, borderColor: '#111111' }} />
    </View>
  );
}

/** Controls only some people can use: keyboard and screen reader defects. */
export function ControlsLab() {
  const [speed, setSpeed] = useState(3);
  return (
    <View style={{ flex: 1, alignSelf: 'stretch', backgroundColor: '#ffffff', paddingTop: 120, paddingHorizontal: 24, gap: 20 }}>
      {/* keyboard-unreachable (Android): keyboards, D-pads and Switch Access skip it. */}
      <Pressable accessibilityRole="button" focusable={false} onPress={() => {}} style={{ height: 48, backgroundColor: '#e5e7eb', justifyContent: 'center', paddingHorizontal: 16 }}>
        <Text style={{ color: '#000000', fontSize: 16 }}>Skip intro</Text>
      </Pressable>

      {/* adjustable-no-actions and missing-state: a custom slider screen readers cannot change. */}
      <View accessible accessibilityRole="adjustable" accessibilityLabel="Volume" style={{ height: 32, backgroundColor: '#e5e7eb', justifyContent: 'center' }}>
        <View style={{ width: '40%', height: 8, backgroundColor: '#1d4ed8' }} />
      </View>

      {/* No issue: a custom slider with its value and increment/decrement actions. */}
      <View
        accessible
        accessibilityRole="adjustable"
        accessibilityLabel="Speed"
        accessibilityValue={{ min: 0, max: 10, now: speed }}
        accessibilityActions={[{ name: 'increment' }, { name: 'decrement' }]}
        onAccessibilityAction={(e) => setSpeed((v) => Math.max(0, Math.min(10, v + (e.nativeEvent.actionName === 'increment' ? 1 : -1))))}
        style={{ height: 32, backgroundColor: '#e5e7eb', justifyContent: 'center' }}>
        <View style={{ width: `${speed * 10}%`, height: 8, backgroundColor: '#059669' }} />
      </View>

      {/* link-colour-only: "help centre" differs from the text by colour alone; "privacy policy" is underlined (no issue). */}
      <Text style={{ fontSize: 16, color: '#000000' }}>
        Questions? Visit the{' '}
        <Text accessibilityRole="link" style={{ color: '#0645ad' }} onPress={() => {}}>
          help centre
        </Text>{' '}
        or read the{' '}
        <Text accessibilityRole="link" style={{ color: '#0645ad', textDecorationLine: 'underline' }} onPress={() => {}}>
          privacy policy
        </Text>
        .
      </Text>
    </View>
  );
}

function ShareButton({ label }: { label: string }) {
  return (
    <Pressable accessibilityRole="button" accessibilityLabel={label} onPress={() => {}} style={{ width: 48, height: 48 }}>
      <Image source={require('@/assets/images/icon.png')} style={{ width: 48, height: 48 }} />
    </Pressable>
  );
}

/**
 * inconsistent-identification, across the two variants: "Search" is a button on the first and a link
 * on the second; the same ShareButton is named "Share", then "Send".
 */
export function ConsistencyLab({ second = false }: { second?: boolean }) {
  return (
    <View style={{ flex: 1, alignSelf: 'stretch', backgroundColor: '#ffffff', paddingTop: 120, paddingHorizontal: 24, gap: 20 }}>
      <Text accessibilityRole="header" style={{ fontSize: 24, fontWeight: 'bold', color: '#000000' }}>{second ? 'Article' : 'Feed'}</Text>
      <Pressable accessibilityRole={second ? 'link' : 'button'} onPress={() => {}} style={{ height: 48, justifyContent: 'center' }}>
        <Text style={{ fontSize: 16, color: '#000000' }}>Search</Text>
      </Pressable>
      <ShareButton label={second ? 'Send' : 'Share'} />
    </View>
  );
}

/** message-too-fast: a toast removed two seconds after it appears. */
export function ToastLab() {
  const [toast, setToast] = useState(false);
  useEffect(() => {
    const show = setTimeout(() => setToast(true), 500);
    const hide = setTimeout(() => setToast(false), 2500);
    return () => {
      clearTimeout(show);
      clearTimeout(hide);
    };
  }, []);
  return (
    <View style={{ flex: 1, alignSelf: 'stretch', backgroundColor: '#ffffff', paddingTop: 120, paddingHorizontal: 24 }}>
      <Text accessibilityRole="header" style={{ fontSize: 24, fontWeight: 'bold', color: '#000000' }}>Messages</Text>
      {toast && (
        <View style={{ position: 'absolute', left: 24, right: 24, bottom: 120, padding: 16, backgroundColor: '#111827' }}>
          <Text style={{ color: '#ffffff', fontSize: 16 }}>Message sent</Text>
        </View>
      )}
    </View>
  );
}

/**
 * focus-not-moved: a sheet that opens over the screen shortly after it, without moving screen reader
 * focus into it. With moveFocus, it focuses its title (no issue).
 */
export function SheetLab({ moveFocus = false }: { moveFocus?: boolean }) {
  const [open, setOpen] = useState(false);
  const title = useRef<ComponentRef<typeof View>>(null);
  useEffect(() => {
    const timer = setTimeout(() => setOpen(true), 800);
    return () => clearTimeout(timer);
  }, []);
  useEffect(() => {
    if (open && moveFocus && title.current) AccessibilityInfo.sendAccessibilityEvent(title.current, 'focus');
  }, [open, moveFocus]);
  return (
    <View style={{ flex: 1, alignSelf: 'stretch', backgroundColor: '#ffffff', paddingTop: 120, paddingHorizontal: 24 }}>
      <Text accessibilityRole="header" style={{ fontSize: 24, fontWeight: 'bold', color: '#000000' }}>Orders</Text>
      <Pressable accessibilityRole="button" onPress={() => setOpen(true)} style={{ marginTop: 16, height: 48, justifyContent: 'center' }}>
        <Text style={{ fontSize: 16, color: '#1d4ed8' }}>Filter orders</Text>
      </Pressable>
      {open && (
        <View style={{ position: 'absolute', left: 0, right: 0, bottom: 0, height: 320, backgroundColor: '#f3f4f6', padding: 24, gap: 12 }}>
          <View ref={title} accessible accessibilityRole="header">
            <Text style={{ fontSize: 20, fontWeight: 'bold', color: '#000000' }}>Filters</Text>
          </View>
          <Pressable accessibilityRole="button" onPress={() => setOpen(false)} style={{ height: 48, justifyContent: 'center' }}>
            <Text style={{ fontSize: 16, color: '#000000' }}>Apply filters</Text>
          </Pressable>
        </View>
      )}
    </View>
  );
}

/** What is hard to see, and an action that runs too early. */
export function LooksLab() {
  const [remember, setRemember] = useState(false);
  return (
    <View style={{ flex: 1, alignSelf: 'stretch', backgroundColor: '#ffffff', paddingTop: 120, paddingHorizontal: 24, gap: 20 }}>
      {/* low-contrast, measured on the screen: white text over a light image. */}
      <ImageBackground source={require('@/assets/images/lab-light.png')} style={{ height: 120, justifyContent: 'flex-end', padding: 12 }}>
        <Text style={{ color: '#ffffff', fontSize: 18 }}>Summer collection</Text>
      </ImageBackground>

      <View style={{ flexDirection: 'row', gap: 16, alignItems: 'center' }}>
        {/* non-text-contrast: a pale icon on white. */}
        <Pressable accessibilityRole="button" accessibilityLabel="Favourite" onPress={() => {}} style={{ width: 48, height: 48, justifyContent: 'center', alignItems: 'center' }}>
          <Image source={require('@/assets/images/icon.png')} style={{ width: 32, height: 32, tintColor: '#e5e7eb' }} />
        </Pressable>
        {/* non-text-contrast: a checkbox outline that can hardly be seen. */}
        <Pressable
          accessibilityRole="checkbox"
          accessibilityLabel="Remember me"
          accessibilityState={{ checked: remember }}
          onPress={() => setRemember((v) => !v)}
          style={{ width: 28, height: 28, borderWidth: 2, borderColor: '#e5e7eb' }}
        />
      </View>

      {/* pointer-down: sends as soon as the finger goes down; it cannot be cancelled by sliding off. */}
      <Pressable accessibilityRole="button" onPressIn={() => {}} style={{ height: 48, backgroundColor: '#1d4ed8', justifyContent: 'center', paddingHorizontal: 16 }}>
        <Text style={{ color: '#ffffff', fontSize: 16 }}>Send now</Text>
      </Pressable>
    </View>
  );
}

/** audio-autoplay: sound that starts by itself, with no control (the track is too quiet to hear). */
export function SoundLab() {
  const player = useVideoPlayer(require('@/assets/videos/lab-tone.m4a'), (p) => {
    p.loop = true;
    p.play();
  });
  return (
    <View style={{ flex: 1, alignSelf: 'stretch', backgroundColor: '#ffffff', paddingTop: 120, paddingHorizontal: 24, gap: 20 }}>
      <Text accessibilityRole="header" style={{ fontSize: 24, fontWeight: 'bold', color: '#000000' }}>Welcome</Text>
      <VideoView player={player} nativeControls={false} style={{ height: 120 }} />
    </View>
  );
}

/** Layouts that break with more space between letters and lines, a larger display, or right to left. */
export function LayoutLab() {
  return (
    <View style={{ flex: 1, alignSelf: 'stretch', backgroundColor: '#ffffff', paddingTop: 120, paddingHorizontal: 24, gap: 20 }}>
      <Text accessibilityRole="header" style={{ fontSize: 24, fontWeight: 'bold', color: '#000000' }}>Plans</Text>

      {/* text-spacing: a fixed-height box that clips its text once lines and letters get more space. */}
      <View style={{ height: 44, overflow: 'hidden' }}>
        <Text style={{ fontSize: 16, color: '#000000' }}>Free delivery on orders over 50 euros, returns within 30 days.</Text>
      </View>

      {/* At the largest display size (Android): three fixed-width options no longer fit; the last is cut off. */}
      <View style={{ flexDirection: 'row', gap: 12, overflow: 'hidden' }}>
        {['Monthly', 'Quarterly', 'Yearly'].map((plan) => (
          <Pressable key={plan} accessibilityRole="button" onPress={() => {}} style={{ width: 96, height: 40, justifyContent: 'center', backgroundColor: '#e5e7eb' }}>
            <Text style={{ fontSize: 16, color: '#000000', textAlign: 'center' }}>{plan}</Text>
          </Pressable>
        ))}
      </View>

      {/* rtl-not-mirrored: a value bubble placed with translateX keeps its left-to-right offset. */}
      <View style={{ height: 32, backgroundColor: '#f3f4f6' }}>
        <Text style={{ position: 'absolute', top: 6, fontSize: 14, color: '#000000', transform: [{ translateX: 120 }] }}>40%</Text>
      </View>

      {/* rtl-icon: an arrow that keeps pointing right in right-to-left layout. */}
      <Pressable accessibilityRole="button" onPress={() => {}} style={{ flexDirection: 'row', gap: 8, alignItems: 'center', height: 48 }}>
        <Text style={{ fontSize: 16, color: '#1d4ed8' }}>Next step</Text>
        <Text style={{ fontSize: 16, color: '#1d4ed8' }}>{'\u2192'}</Text>
      </Pressable>
    </View>
  );
}

/**
 * talkback-order: the title is drawn at the top by moving it up (translateY) out of a view that comes
 * after the buttons. TalkBack orders views by where they are laid out, not where they are drawn: it
 * reads the title last.
 */
export function OrderLab() {
  return (
    <View style={{ flex: 1, alignSelf: 'stretch', backgroundColor: '#ffffff', paddingTop: 200, paddingHorizontal: 24, gap: 16 }}>
      <View style={{ gap: 16 }}>
        <Pressable accessibilityRole="button" onPress={() => {}} style={{ height: 48, justifyContent: 'center', backgroundColor: '#e5e7eb', paddingHorizontal: 16 }}>
          <Text style={{ fontSize: 16, color: '#000000' }}>Archive</Text>
        </Pressable>
        <Pressable accessibilityRole="button" onPress={() => {}} style={{ height: 48, justifyContent: 'center', backgroundColor: '#e5e7eb', paddingHorizontal: 16 }}>
          <Text style={{ fontSize: 16, color: '#000000' }}>Delete</Text>
        </Pressable>
      </View>
      <View style={{ height: 40 }}>
        <Text accessibilityRole="header" style={{ fontSize: 24, fontWeight: 'bold', color: '#000000', transform: [{ translateY: -200 }] }}>Inbox</Text>
      </View>
    </View>
  );
}

/** missing-label: icon buttons without a name (the editor suggests one from each icon's file name). */
export function IconsLab() {
  return (
    <View style={{ flex: 1, alignSelf: 'stretch', backgroundColor: '#ffffff', paddingTop: 120, paddingHorizontal: 24, flexDirection: 'row', gap: 16 }}>
      <Pressable accessibilityRole="button" onPress={() => {}} style={{ width: 48, height: 48 }}>
        <Image source={require('@/assets/images/tabIcons/home.png')} style={{ width: 48, height: 48 }} />
      </Pressable>
      <Pressable accessibilityRole="button" onPress={() => {}} style={{ width: 48, height: 48 }}>
        <Image source={require('@/assets/images/tabIcons/explore.png')} style={{ width: 48, height: 48 }} />
      </Pressable>
    </View>
  );
}

const field = (borderColor: string) => ({ height: 44, borderWidth: 1, borderColor, paddingHorizontal: 8, color: '#000000' });

preview(<AccessibilityLab />);
preview(<AccessibilityLab overlay />);
preview(<FlashingLab />);
preview(<ControlsLab />);
preview(<ConsistencyLab />);
preview(<ConsistencyLab second />);
preview(<ToastLab />);
preview(<SheetLab />);
preview(<SheetLab moveFocus />);
preview(<LooksLab />);
preview(<SoundLab />);
preview(<LayoutLab />);
preview(<OrderLab />);
preview(<IconsLab />);

export default function AccessibilityLabRoute() {
  return <AccessibilityLab />;
}
