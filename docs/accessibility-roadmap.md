# Accessibility audit roadmap

Rules map to **EN 301 549** (V3.2.1, cited in the EU Official Journal; V4.1.1 published September 2026),
clause 11 (software), and to the WCAG success criterion each clause references. National references such
as RAAM build on EN 301 549. Items are checked off when built and verified on the iOS simulator and the
Android emulator.

## 1. Dynamic checks (Dockside changes a setting, re-renders, re-audits)

Accessibility tab → **Run Full Audit**. The device's settings are read first and restored afterwards.

- [x] **Largest text size**: text that does not grow, is clipped or ellipsized, overflows its container or
      overlaps other text (WCAG 1.4.4 Resize text, EN 11.1.4.4.1; WCAG 1.4.10 Reflow, EN 11.1.4.10)
- [x] **Dark mode**: contrast re-checked in the dark appearance (WCAG 1.4.3, EN 11.1.4.3)
- [x] **Increase Contrast (iOS)**: re-audit with the setting on. (Bold Text cannot be switched by
      `simctl`, so it is not covered.)
- [x] **Landscape**: clipped or cut-off content after rotating (WCAG 1.3.4 Orientation, EN 11.1.3.4)

## 2. Screen reader rules

Test screen with each defect: `examples/expo-app/src/app/a11y-lab.tsx` (opened as a preview).

- [x] **Inline links**: a link inside a paragraph (nested `Text` with `onPress`) that screen readers cannot
      focus or activate on its own (WCAG 4.1.2, EN 11.4.1.2.1). React Native gives these spans the link
      role by default; the defect appears when the role is changed. VoiceOver also exposes button spans,
      TalkBack only link spans, so the rule follows the platform.
- [x] **Touch-only controls**: responds to touch through raw touch handlers but is not `accessible`
      (WCAG 2.1.1 Keyboard, EN 11.2.1.1.1)
- [x] **Gesture-only actions**: drag/swipe handlers (PanResponder, swipeable rows) without `accessibilityActions`
      (WCAG 2.5.1 Pointer gestures, EN 11.2.5.1)
- [x] **Overlays without focus containment**: full-screen overlays or custom dialogs without
      `accessibilityViewIsModal` / `aria-modal` (WCAG 2.4.3 Focus order, EN 11.2.4.3)
- [x] **Status messages not announced**: text that changes without a live region or alert role
      (WCAG 4.1.3 Status messages, EN 11.4.1.3.1)
- [x] **Icon buttons**: labelled images inside a button count as its name, as VoiceOver reads them
- [x] **Screen titles**: a screen without a header title, tab title or heading (WCAG 2.4.2, EN V4.1.1 11.2.4.2
      "Non-web software titled"; void in V3.2.1)

## 3. Forms

- [x] **Input purpose**: email, name, phone, address, username and one-time-code fields without
      `autoComplete` (iOS: `textContentType`) (WCAG 1.3.5 Identify input purpose, EN 11.1.3.5.1). Suggests
      values React Native maps on both platforms; password fields are recognised from secure entry.
- [x] **Errors shown only by colour**: a field with a red border and no error text next to it
      (WCAG 1.4.1 Use of colour, EN 11.1.4.1; WCAG 3.3.1 Error identification, EN 11.3.3.1.1)
- [x] **Error messages not announced**: error text next to a field that is not in its label or hint, nor
      in a live region (React Native has no "invalid" accessibility state, so text is the only channel)
      (WCAG 3.3.1, EN 11.3.3.1.1; WCAG 3.3.3 Error suggestion, EN 11.3.3.3)

## 4. Media and motion

- [x] **Video without captions**: `expo-video` players whose loaded video has no subtitle track, and
      `react-native-video` players without `textTracks` (WCAG 1.2.2 Captions, EN 11.1.2.2)
- [x] **Moving content that cannot be paused**: Run Full Audit watches the device screen for 7.5 s; regions
      still changing after 5 s are mapped to their components. Video with native controls and progress
      spinners are skipped; with a Pause/Stop control on screen it becomes a manual check
      (WCAG 2.2.2 Pause, stop, hide, EN 11.2.2.2)

## 5. Coverage and reporting

- [x] **Native accessibility tree**: what iOS and Android actually expose, including native views (tab
      bars), compared with the React model. Accessibility tab → **Native tree**. iOS: `dockside-sim-helper
      --accessibility` (AccessibilityPlatformTranslation, as idb; containers without children, such as the
      iOS 26 tab bar, are hit-tested). Android: `android-helper` (UiAutomation through app_process; unlike
      `uiautomator dump` it works while the screen animates). Native-only controls are audited for a name
      and target size.
- [x] **Audit every screen**: Accessibility tab → **Audit Every Screen** opens each Expo Router route (or
      React Navigation screen), audits it and returns to the starting screen. Routes with parameters, and
      routes the navigator does not show, are listed with the reason they were skipped.
- [x] **Conformance report**: Accessibility tab → **Export Report…** writes an HTML report: every clause 11
      success criterion (EN V3.2.1 and V4.1.1, with WCAG numbers) with a status overall and per screen
      (Failed, To review, No issues found, Not applicable, Manual check, Run Full Audit), and each screen's
      screenshot with its issues outlined and numbered. Automated results are never reported as "passed".

## 6. More checks on the running app

- [x] **Flashing content**: the motion watcher keeps every streamed frame and counts brightness flashes
      (opposite changes of 10 % relative luminance, darker side below 0.80); more than three a second over
      at least 2.5 % of the screen fails (WCAG 2.3.1 Three flashes or below threshold, EN 11.2.3.1).
      No exception for pausable video. Test preview: `FlashingLab` (kept off the lab screen).
- [x] **Reduce Motion respected**: when something keeps moving, Run Full Audit turns Reduce Motion on (iOS:
      the accessibility preference and its change notification; Android: "Remove animations", animation
      scales 0) and watches again; animations that still move ignore it (video and spinners are skipped).
      WCAG 2.3.3 (AAA, outside EN 301 549): reported as a warning.
- [x] **Keyboard and Switch Control reach** (WCAG 2.1.1 Keyboard, EN 11.2.1.1.1): on Android, controls with
      `focusable={false}` / `tabIndex={-1}` (React Native then drops the click that Enter, the D-pad centre
      key and Switch Access send), and native clickable views that are not focusable (from the native tree).
      Controls that are not accessibility elements at all were already reported as touch-only; iOS's Full
      Keyboard Access and Switch Control follow accessibility elements, so nothing more is needed there.
- [x] **Focus after panels open** (WCAG 2.4.3 Focus order, EN 11.2.4.3): sheets, dialogs and menus drawn
      over the screen (absolutely positioned, at least 15 % of it, with a control) that appeared after the
      view they are drawn in, without the app moving screen reader focus into them. Focus moves are
      recorded by wrapping `AccessibilityInfo.sendAccessibilityEvent` / `setAccessibilityFocus` (Metro's
      module registry, development builds). Native `Modal` and native-stack screens move focus by
      themselves and are not reported. Test previews: `SheetLab` (with and without moving focus).
- [x] **Adjustable controls without actions** (WCAG 4.1.2, EN 11.4.1.2.1): custom views with the
      adjustable / slider / spinbutton role but without increment and decrement actions and an
      `onAccessibilityAction` handler (VoiceOver's swipe up/down, TalkBack's volume keys), or without a
      value. Native sliders are left out. Test preview: `ControlsLab`.
- [x] **Links shown only by colour** (WCAG 1.4.1 Use of colour, EN 11.1.4.1; failure F73): tappable spans
      and link spans inside a paragraph whose style differs from the text around it only by colour (no
      underline, weight, style, font, size or background). Touch screens have no hover or focus ring to
      make up for it. Test preview: `ControlsLab`.
- [x] **Consistency across screens** (WCAG 3.2.4 Consistent identification; void for software in EN 301 549,
      so reported against WCAG only): Audit Every Screen compares the screens' screen reader stops. The
      same name with a different role is a warning; the same app component (once per screen, same role)
      with a different name is a suggestion to check. Test previews: `ConsistencyLab` (two variants).
- [x] **Messages that disappear too fast** (WCAG 2.2.1 Timing adjustable, EN 11.2.2.1): toasts, snackbars
      and alerts (text in a live region or alert, or small text drawn over the screen; loading indicators
      left out) removed less than five seconds after they appeared while the view they were shown in
      stays. Followed from the runtime's start; reported while that screen is shown. Test preview:
      `ToastLab`. (Also fixed: the text-change follower skipped what came after a text in a container.)

## 7. In the editor

- [x] **Quick fixes**: after an audit, its issues are shown on the JSX elements that created them (creation
      sites mapped through Metro's source maps; for wrapper components that pass their props on, where the
      wrapper is used), and Alt+Enter edits the JSX: add a role (button, header), a label (from the icon's
      name or the image's file name), autoComplete, accessibilityLabel from a placeholder, mark an image
      decorative, remove allowFontScaling / maxFontSizeMultiplier / focusable / tabIndex, add increment and
      decrement actions, underline a link. Verified end to end: the fix applied in the editor, Fast
      Refresh, and the issue gone from the device.
- [x] **Checks while you type**: the "React native accessibility" inspection (Settings → Editor →
      Inspections → Dockside) on JSX elements imported from react-native: pressables without a role or a name,
      accessible images without a label, allowFontScaling={false} and low maxFontSizeMultiplier, fields
      named by their placeholder or without a purpose, focusable={false} / tabIndex={-1}, touch-only views,
      adjustable views without actions; with the same fixes. Audit issues it already reports are not shown
      twice.

## 8. Reporting

- [x] **Compare with the last audit**: Accessibility tab → **Save as Baseline** writes
      `.dockside/accessibility-baseline.json` in the project (shareable, reviewable). Later audits of the same
      screens are compared with it: the panel marks new issues and sums up new / fixed / still open; the
      report has a "Since the baseline" section with the fixed issues and "new" badges. Issues are matched
      by rule, screen, components, element and the text the message quotes; not by position or measured
      values.
- [x] **CI output**: **Export Report…** also writes JSON (every issue, criterion and screen, with the baseline
      comparison) and JUnit XML (a test suite per screen, a test case per success criterion: errors fail,
      only new errors when a baseline exists; warnings are listed; manual, not applicable and full-audit
      criteria are skipped). The MCP tool `rn_accessibility_audit` (scope screen / full / all, format json /
      junit) returns the same to agents and scripts.

## 9. Last checks on the running app

- [x] **Contrast measured from pixels**: text drawn over images, gradients or translucent backgrounds,
      where the style colours do not tell what is behind the text: the text's colour against the pixels
      around it in the device screenshot (WCAG 1.4.3, EN 11.1.4.3).
      Verified: white text over the lab's light image measures 1.2:1 on both platforms; dark text on white gives no false alarm.
- [x] **Non-text contrast of icons and controls**: icon glyphs and tinted icon images, the borders of
      checkboxes, radio buttons and other outlined controls, against what is behind them; at least 3:1
      (WCAG 1.4.11, EN 11.1.4.11). Text fields were already checked.
      Covers tinted images, expo-symbols SymbolView, icon fonts (3:1) and outlined checkbox / radio / switch views.
- [x] **Largest display size (Android)**: Run Full Audit also sets the largest display size (screen
      density) and looks for clipped, overlapping and off-screen content (WCAG 1.4.4 / 1.4.10, EN 11.1.4.4.1 /
      11.1.4.10). iOS Display Zoom cannot be switched on a running simulator: not checked there.
      Verified: at 540 dpi the Pixel's screen is 320 dp wide and the lab's third plan runs 40 dp past its row (reflow); the density override is put back.
- [x] **Right-to-left layout**: Run Full Audit forces the right-to-left layout (I18nManager), reloads, and
      reports content that is clipped or overlaps, elements that are not mirrored, and arrow icons that
      still point the left-to-right way (WCAG 1.3.2 Meaningful sequence, EN 11.1.3.2.1), then puts the
      direction back.
      Restarts the app twice (React Native applies the direction at start-up) and matches texts and icons by content. Verified: the lab's translateX bubble (240 pt off, partly off screen) and its → arrow are reported on both platforms; mirrored content is not.
- [x] **Text spacing**: Run Full Audit re-renders text with the WCAG spacing (line height 1.5×, letter
      spacing 0.12×, word spacing 0.16× the font size) and reports text that is clipped or overlaps
      (WCAG 1.4.12, EN 11.1.4.12).
      Applied to the Text components on screen through React DevTools' overrideProps (the React Compiler caches elements, so patching JSX alone is not enough) and to new ones through the JSX runtime. Word spacing has no React Native style: not applied. Text held to a fixed-height view that its lines no longer fit is reported.
- [x] **A real TalkBack run (Android)**: turns TalkBack on, moves its focus through the screen as a user
      swiping right would, records each element it lands on, and compares that order and what is
      announced with Dockside's model; TalkBack is put back as it was.
      Swipes are sent as touches on the emulator's screen (TalkBack ignores `adb shell input` swipes); focus is read
      with the helper's new `focus` mode. TalkBack's first-start notification prompt is granted up front. Reported:
      elements read after something shown below them, and model controls TalkBack never reached; the report lists
      what TalkBack read. Finding: TalkBack orders views by where they are laid out, so absolute overlays are
      read in visual order on Android; only content moved by a transform is read out of order.

## 10. More checks on the code

- [x] **Actions on touch down**: `onPressIn` (or a view's `onTouchStart`) doing the work
      without `onPress`, so people cannot slide off to cancel (WCAG 2.5.2 Pointer cancellation,
      EN 11.2.5.2); in the audit and in the editor.
      Pressables and Touchables with onPressIn and no onPress, and views acting on onTouchStart; the editor fix renames onPressIn to onPress.
- [x] **Shake or tilt only**: `expo-sensors` (Accelerometer, DeviceMotion, Gyroscope) or shake listeners in
      the project: an action triggered by moving the device needs a button too, and a way to turn motion
      off (WCAG 2.5.4 Motion actuation, EN 11.2.5.4).
      Listed once per file that imports a sensor or shake library, at the import line.
- [x] **Sound that plays by itself**: a video or audio player playing with sound for more than 3 s
      without a pause, stop or mute control (WCAG 1.4.2 Audio control, EN 11.1.4.2).
      expo-video players (playing, unmuted, longer than 3 s or looping, no native controls) and react-native-video; an error where the player reports an audio track (Android), a warning where it cannot tell (iOS local files).

## 11. Tools

- [x] **Colour-blindness and greyscale views**: the device panel can show the screen as people with
      protanopia, deuteranopia, tritanopia or no colour vision see it, and blurred (low vision).
      Device panel toolbar → Color Vision (Machado et al. 2009 simulations at full severity, greyscale, blur).
      Verified by painting streamed frames from both devices through the panel's screen: no colour left in greyscale.
- [x] **Suggested labels and fix all**: icon buttons get a suggested label from the icon's name
      (`name="trash"` → "Delete"); the inspection's fixes can be applied to the whole file.
      About 40 common icon names (Ionicons, Material, Font Awesome, Feather, SF Symbols) map to what the button does
      (`trash-outline` → "Delete", `chevron.left` → "Back"). "Fix all 'React Native accessibility' problems in file"
      (Alt+Enter submenu) applies the first fix of every problem in the file, each element getting its own suggested label;
      each kind of fix has its own family name. Verified: the lab's two unnamed icon buttons are
      named Home and Explore from the editor and announced so on both devices.
- [x] **Command-line audit**: an IDE command (`dockside-a11y`) that runs headless, opens the project, audits
      the app on the running device and writes the JSON, JUnit and HTML reports, for CI.
      `webstorm dockside-a11y <project> [--platform ios|android] [--device <name>] [--scope screen|full|all] [--route <path>]
      [--preview <title>] [--out <dir>] [--metro-port <port>] [--fail-on error|warning|none]`; exit code 1 on errors (new
      errors only against a baseline), 2 for wrong arguments, 3 when the app cannot be audited. With WebStorm already
      running, the command runs in it. From this repository: `./gradlew :plugin:runA11yAudit -PauditArgs="…"` (a headless
      IDE with its own sandbox; it takes the runIde sandbox's license, or `-PlicenseKey=<file>`). Verified headless on both
      devices: the app is run, LooksLab audited, the JSON, JUnit and HTML reports written, exit code 1.
