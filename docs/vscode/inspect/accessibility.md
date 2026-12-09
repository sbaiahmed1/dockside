# Accessibility

**Phase:** P3 · **Status:** done

## Goal

An Accessibility view audits the screen the app shows and lists issues with their severity, rule and
EN 301 549 / WCAG reference; a Screen reader tab shows what VoiceOver or TalkBack focuses and announces, in
order; a Native tree tab shows what iOS and Android actually expose. **Run Full Audit** adds the dynamic checks
(moving and flashing content, largest text and display size, text spacing, dark mode, Increase Contrast,
landscape, right-to-left, a real TalkBack walk) and restores the device. **Audit Every Screen** visits every
route. Results can be outlined on the device, filtered by severity, saved as a baseline (new / open / fixed),
and exported as an HTML conformance report, JSON or JUnit XML. In the editor, JSX elements get diagnostics as
you type and after an audit, with quick fixes and "fix all in file". The device view can simulate colour
blindness and low vision. A headless command runs the audit in CI. Everything in
[docs/accessibility-roadmap.md](../../accessibility-roadmap.md) carries over, with the same clause mapping.

## JetBrains reference

- Kotlin: `plugin/src/main/kotlin/dev/dockside/a11y/AccessibilityService.kt` (`IssueSeverity`,
  `StandardReference` (EN V3.2.1, EN V4.1.1, WCAG, title; `of(rule)` table), `A11yIssue`, `FocusStop`,
  `Inventory`, `ScreenAudit`, `AuditResult`; `audit`, `fullAudit(steps)` with steps `motion, text, display,
  spacing, dark, contrast, landscape, rtl, talkback`, `auditAllScreens`, `combine`, `watchScreen`,
  `reduceMotionIssues`, `layoutChange`, `contrastUnder`, `locate`, `open`, `saveBaseline`, `setOutlined`,
  `result`/`baseline`/`comparison`/`locations` state)
- Kotlin: `plugin/src/main/kotlin/dev/dockside/a11y/Baseline.kt` (fingerprints, `.dockside/accessibility-baseline.json`,
  `compare` → new / open / fixed), `plugin/src/main/kotlin/dev/dockside/a11y/Exports.kt` (`json`, `junit`),
  `plugin/src/main/kotlin/dev/dockside/a11y/ConformanceReport.kt` (`html`),
  `plugin/src/main/kotlin/dev/dockside/a11y/Consistency.kt`, `plugin/src/main/kotlin/dev/dockside/a11y/MotionDetector.kt`,
  `plugin/src/main/kotlin/dev/dockside/a11y/NativeAccessibility.kt`, `plugin/src/main/kotlin/dev/dockside/a11y/PixelContrast.kt`,
  `plugin/src/main/kotlin/dev/dockside/a11y/TalkBackWalk.kt`
- Kotlin: `plugin/src/main/kotlin/dev/dockside/a11y/HeadlessAudit.kt` (`Options`, `parse`, `run`, exit codes;
  `DocksideAuditStarter : ApplicationStarter` registered as `<appStarter id="dockside-a11y">` in
  `plugin/src/main/resources/META-INF/plugin.xml`; `processExternalCommandLine` runs in an IDE already open;
  Gradle task `runA11yAudit` in `plugin/build.gradle.kts`)
- Editor: `plugin/src/main/kotlin/dev/dockside/a11y/editor/AccessibilityJsxInspection.kt` (`LocalInspectionTool`
  on `XmlTag`s imported from `react-native`; `problems(tag, component)` rules: `pointer-down`, `missing-role`,
  `missing-label`, `keyboard-unreachable`, `image-label`, `no-font-scaling`, `max-font-scale`,
  `placeholder-label`, `input-purpose`, `touch-only`, `adjustable-no-actions`),
  `plugin/src/main/kotlin/dev/dockside/a11y/editor/AuditIssueAnnotator.kt` (`ExternalAnnotator` placing the last
  audit's issues on the JSX that created them, skipping what the inspection already reports; `tagAt`),
  `plugin/src/main/kotlin/dev/dockside/a11y/editor/JsxA11y.kt` (`attr`, `literal`, `hasContentText`,
  `iconLabel`, `suggestedLabel`, `reactNativeImports`, `fixesFor`: `AddAttributeFix`, `RemoveAttributeFix`,
  `RenameAttributeFix`, `UnderlineFix` as `LocalQuickFix`es); `<localInspection shortName="DocksideAccessibility">`
  and `<externalAnnotator>` in `plugin.xml`
- UI: `plugin/src/main/kotlin/dev/dockside/ui/AccessibilityPanel.kt` (tabs Issues, Screen reader, Native tree;
  actions Run Audit, Run Full Audit, Audit Every Screen, Save as Baseline, Export Report…, Outline Issues on
  Device, Show Errors / Warnings / Suggestions; audit on first show; double-click opens code),
  `plugin/src/main/kotlin/dev/dockside/ui/ColorVision.kt` (Normal, Protanopia, Deuteranopia, Tritanopia,
  Greyscale, Blurred (Low Vision); Machado 2009 matrices) used by `plugin/src/main/kotlin/dev/dockside/ui/DeviceScreen.kt`
- runtime-js: `runtime-js/src/a11y.ts` (`a11yAudit`), `runtime-js/src/conditions.ts` (`setDirection`,
  `setTextSpacing`, `setPseudoLocalization`), `runtime-js/src/layout.ts` (`layoutSnapshot`, `layoutCompare`),
  `runtime-js/src/motion.ts` (`motionIssues`)
- Helpers: `sim-helper/Sources/dockside-sim-helper/main.swift` (`--accessibility`),
  `android-helper/src/dev/dockside/a11y/Dump.java` (UiAutomation dump through `app_process`)
- MCP: `rn_accessibility_audit` in `plugin/src/main/kotlin/dev/dockside/mcp/DocksideTools.kt`
- Tests: `plugin/src/test/kotlin/dev/dockside/a11y/` (`AccessibilityParsingTest`, `BaselineExportsTest`,
  `ConformanceReportTest`, `ConsistencyTest`, `MotionDetectorTest`, `NativeAccessibilityTest`, `LastChecksTest`,
  the `Accessibility*IntegrationTest`s), `plugin/src/test/kotlin/dev/dockside/a11y/editor/AccessibilityJsxInspectionTest.kt`,
  `plugin/src/test/kotlin/dev/dockside/ui/ColorVisionTest.kt`, `runtime-js/test/a11y.test.ts`, `runtime-js/test/motion.test.ts`
- Test screen: `examples/expo-app/src/app/a11y-lab.tsx`

## Core work

Everything under `a11y/` except `a11y/editor/` and the `ApplicationStarter` moves to `core`: the service,
`StandardReference` (the single source of the EN 301 549 / WCAG mapping), baseline, exports, conformance
report, consistency, motion and flash detection, pixel contrast, native tree parsing and the TalkBack walk.
`HeadlessAudit.run` takes a `DocksideContext` instead of a `Project`. `ColorVision.pixel` moves to `core` for
its unit test, but in VS Code the filter runs in the webview (below).

The editor rules (`AccessibilityJsxInspection.problems`, `JsxA11y`) are PSI code and are ported to TypeScript in
the extension. To avoid a second copy of the clause table, the extension gets references from the daemon
(`a11y.references`) and renders the same `short` text.

| Daemon method or event | Kind | Params → result / payload |
|---|---|---|
| `a11y.get` | request | `{}` → `A11yState { result?, outlined, hasBaseline }` |
| `a11y.audit` | request | `{ scope: "screen" \| "full" \| "all", steps?: ("motion"\|"text"\|"display"\|"spacing"\|"dark"\|"contrast"\|"landscape"\|"rtl"\|"talkback")[] }` → `{ result?, stopped, message? }` (one audit at a time; progress through `a11y/task`) |
| `a11y.cancel` | request | `{}` → `{}` (a full audit puts the settings back) |
| `a11y.getTask` | request | `{}` → `A11yTask { task?, text? }` |
| `a11y.show` | request | `{ issue? \| stop? \| native? }` (indexes) → `{}`: outlined for 4 s through `inspector/highlight`; an issue of another screen opens that route first |
| `a11y.open` | request | `{ issue? \| stop? }` → `{ opened, message? }` (the creation site, or the configuration file and line) |
| `a11y.setOutlined` | request | `{ on }` → `{}` |
| `a11y.saveBaseline` | request | `{}` → `{ path? }` |
| `a11y.export` | request | `{ path, format?: "html" \| "json" \| "xml" }` (from the extension when absent) → `{ path, format }` |
| `a11y.locations` | request | `{}` → `{ locations: A11yLocation[] }` |
| `a11y.references` | request | `{ rules: string[] }` → `{ references: [{ rule, short, description }] }` |
| `a11y/result` | event | `A11yState`: a new result, comparison, baseline or outline switch |
| `a11y/locations` | event | `{ locations: [{ file, line, index, rule, severity, title, message, reference }] }` (creation sites mapped through Metro's source maps, and configuration files) |
| `a11y/outline` | event | `{ on, boxes: [{ rect, severity }] }` |
| `a11y/task` | event | `A11yTask` |

`A11yResult` is what the views show of the Kotlin `AuditResult`: `issues` (index, rule, severity, title, message,
component, element, reference, standard, frame, screen, file, line, isNew), `focus` (index, order, announcement,
component, element, frame), `native` (role, text, status, frame; absent when the tree could not be read),
`nativeOnly`, `checked`, `platform`, `screenReader`, `full`, `screenName`, `screens` (screen, audited, issues,
note) and `comparison` (savedAt, new, fixed, open). Screenshots stay in the daemon, for the HTML report.

Headless CI: the daemon binary gets a command-line mode, replacing the `ApplicationStarter`:

```
dockside-daemon a11y <project> [--platform ios|android] [--device <name or id>] [--scope screen|full|all]
    [--route <path>] [--preview <title>] [--out <dir>] [--metro-port <port>] [--fail-on error|warning|none]
```

Same arguments as `HeadlessAudit.USAGE`, same outputs (`accessibility.json`, `accessibility.xml`,
`accessibility.html`) and exit codes (1 errors, new errors only against a baseline; 0 none; 2 wrong arguments;
3 the app could not be audited). It needs no VS Code and no JetBrains IDE.

## VS Code surface

- The Accessibility tab of the Dockside panel (Inspect → Accessibility, `webview/a11y/AccessibilityView.tsx`):
  toolbar Run Audit, Run Full Audit, Audit Every Screen, Cancel (while one runs), Save as Baseline, Export
  Report…, Outline Issues on Device, Show Errors / Warnings / Suggestions; a summary line (or the running audit's
  step); tabs Issues, "<VoiceOver or TalkBack> (N stops)" and "Native tree (N, M native only)".
- Commands: `dockside.a11y.audit`, `dockside.a11y.fullAudit`, `dockside.a11y.auditAllScreens`,
  `dockside.a11y.cancel`, `dockside.a11y.saveBaseline`, `dockside.a11y.export` (`window.showSaveDialog` with
  filters HTML / JSON / JUnit XML, default `accessibility-report.html`; HTML opened with `env.openExternal`),
  `dockside.a11y.outline.toggle`, `dockside.a11y.fixAllInFile`.
- Diagnostics: one `DiagnosticCollection` for both sources (`src/a11y/A11yControl.ts`): range = the tag name
  of the JSX element; as you type a warning with "<message> (<reference>)"; from the audit ERROR / WARNING /
  INFO → `Error` / `Warning` / `Information` with "Accessibility: <title>. <message> (<reference>)";
  `code` = the rule, `source` "Dockside". Configuration issues (`app.json`, manifests) sit on their line.
- Code actions: a `CodeActionProvider` with `QuickFix` per diagnostic (the first one preferred), "Fix all: <kind of
  fix> (N in this file)", "Fix all accessibility problems in this file", and `source.fixAll.dockside`.
- Setting: `dockside.accessibility.checkWhileTyping` (boolean, default `true`).
- The device view: the issues outlined as numbered dashed boxes coloured by severity, and a colour vision menu
  (Normal, Protanopia, Deuteranopia, Tritanopia, Greyscale, Blurred) applied as a CSS filter on the screen's
  canvas: an SVG `feColorMatrix` with the `ColorVision` matrices in sRGB, `blur()` for low vision
  (`webview/device/colorVision.ts`).

## Sub-features

- [x] **Run Audit**: the screen shown now.
  - done: `a11y.audit { scope: "screen" }`, `a11y/result`; the tab audits once when first shown while the app
    runs; summary line as the plugin's.
- [x] **Issues table**: severity, rule title, reference, element, message; double-click opens the code.
  - done: a click outlines the element (`a11y.show`, opening its screen first for Audit Every Screen); a
    double-click runs `a11y.open`; the tooltip is the standard's description and the message.
- [x] **Severity filters**: Show Errors / Warnings / Suggestions.
  - done: three toggles kept in the page's state.
- [x] **Screen reader order**: each stop, what it announces, VoiceOver or TalkBack per platform.
  - done: tab "<reader> (N stops)"; click outlines, double-click opens the code.
- [x] **Native tree**: what the OS exposes, compared with the React model; native-only controls audited.
  - done: rows of the plugin's Native tree (role, label and value, status), mismatches in the warning colour;
    a click outlines it.
- [x] **Run Full Audit**: motion and flashing, largest text and display size, text spacing, dark mode, Increase
  Contrast (iOS), landscape, right-to-left, TalkBack walk (Android), Reduce Motion re-check; settings restored.
  - done: `a11y.audit { scope: "full", steps? }` under a cancellable notification with the daemon's steps
    (`a11y/task`); `a11y.cancel` ends it and the settings come back.
- [x] **Audit Every Screen**: every Expo Router route or React Navigation screen, skipped ones with a reason,
  consistency across screens.
  - done: `a11y.audit { scope: "all" }`; the screen is in the Component column, the skipped routes in the summary.
- [x] **Outline issues on device**: numbered rectangles coloured by severity.
  - done: `a11y.setOutlined`, `a11y/outline`; the device view draws every issue with a frame, numbered as in
    the Issues table.
- [x] **Baseline**: `.dockside/accessibility-baseline.json`; later audits show new, open and fixed.
  - done: `a11y.saveBaseline`; "New" badge on issues, and the counts in the summary line.
- [x] **Exports**: HTML conformance report, JSON, JUnit XML.
  - done: `a11y.export` with a save dialog; the app and device names come from the daemon.
- [x] **Checks while you type**: the eleven code rules on JSX elements imported from `react-native`.
  - done: `src/a11y/jsxA11y.ts` ports `problems`, `JsxA11y` and `fixesFor` on the TypeScript AST; recomputed
    300 ms after a change and on open; references from `a11y.references`; `test/unit/jsxA11y.test.ts` has every
    case of `AccessibilityJsxInspectionTest` with the same expectations.
- [x] **Audit issues in the editor**: the last audit's issues on the JSX that created them.
  - done: `a11y/locations` → the element starting on the line (`tagAt`), once per rule and element, rules the
    typing check reports there left to it; also on files that are not open (Problems view).
- [x] **Quick fixes**: add role, add label (suggested from the icon or image), mark image decorative, label from
  placeholder, `autoComplete`, remove `allowFontScaling` / `maxFontSizeMultiplier` / `focusable` / `tabIndex`,
  increment/decrement actions, underline a link, `onPressIn`→`onPress` and `onTouchStart`→`onTouchEnd`.
  - done: each a `WorkspaceEdit`; attributes are added after the tag name, as the plugin does.
- [x] **Fix all in file**: first fix of every problem, each element with its own suggested label.
  - done: `source.fixAll.dockside`, the light bulb's "Fix all …" actions and `dockside.a11y.fixAllInFile`; inserts
    at one place are joined, overlapping edits left out (`combine`).
- [x] **Colour vision and low vision on the device view**.
  - done: the menu in the screen toolbar, kept in the page's state; `test/unit/a11yView.test.ts` as `ColorVisionTest`.
- [x] **Headless CI audit**: `dockside-daemon a11y …`.
  - done: already in the daemon (`AuditCommand`, `HeadlessAudit.run` on `DocksideContext`).
- [ ] **Agent audit**: `rn_accessibility_audit` works unchanged through [agents/mcp.md](../agents/mcp.md).
  - left to that document.

## Depends on

- [foundations/core-extraction.md](../foundations/core-extraction.md) (`a11y/`, `settings/DeviceSettingsService.kt`)
- [foundations/daemon-protocol.md](../foundations/daemon-protocol.md) (`task/progress`, cancellation)
- [foundations/daemon-packaging.md](../foundations/daemon-packaging.md) (CLI entry point)
- [foundations/editor-integration.md](../foundations/editor-integration.md) (Diagnostics, CodeActions, JSX at line)
- [foundations/webview-ui.md](../foundations/webview-ui.md), [foundations/settings.md](../foundations/settings.md),
  [foundations/testing.md](../foundations/testing.md)
- [run-debug/device.md](../run-debug/device.md) (frame stream for motion, overlay), [run-debug/router.md](../run-debug/router.md)
  (every screen), [run-debug/device-settings.md](../run-debug/device-settings.md)
- [component-previews.md](component-previews.md) (restore the open preview after setting changes)

## Acceptance

On `examples/expo-app`, on the iOS simulator and the Android emulator:

1. Open `src/app/a11y-lab.tsx` without running the app: typing diagnostics appear on its unnamed pressables,
   `allowFontScaling={false}` text and placeholder-only field, each with its EN / WCAG reference.
2. Run the app, navigate to the lab, Run Audit: the issues match the JetBrains plugin's list for the same screen;
   double-click opens the line.
3. Outline Issues on Device: numbered boxes appear.
4. Run Full Audit: moving content and the dynamic checks are reported; the device returns to its settings.
5. Save as Baseline, fix one issue with a quick fix, audit again: it is listed as fixed.
6. Export HTML, JSON and JUnit; open the HTML.
7. Switch the device view to Greyscale and Deuteranopia.
8. In a terminal: `dockside-daemon a11y examples/expo-app --platform ios --route /a11y-lab --out /tmp/a11y`
   exits 1 and writes the three files; repeat with `--platform android`.

## Settled during the work

- The Accessibility tab lives in the panel webview next to Styles, Components and Previews, not in a view of
  its own; the outline and colour vision belong to the device view, which reads the boxes from `a11y/result`
  and `a11y/outline`.
- One `a11y.audit {scope, steps}` method covers the screen, full and every-screen audits; `a11y.cancel` stops
  the running one and the device settings a full audit changed are put back.
- The editor checks are a TS port of `AccessibilityJsxInspection` (`vscode/src/a11y/jsxA11y.ts`) with every
  case of its Kotlin test ported. As in the plugin, fixes insert the attribute right after the tag name, and a
  bare attribute (`accessible`) counts as `true`.
- Audit issues that resolve to a file become diagnostics too, prefixed "Accessibility:", skipped where the
  typing check already reports the same rule on the same tag.
- VS Code cancels a code-action request when the set of providers for the document changes, which happens
  right after a file opens; the integration test retries instead of treating the first empty answer as final.
- The fix-all is offered under `source.fixAll.dockside` and as the command "Fix all accessibility problems in
  this file"; it is not enabled on save.
- Colour vision uses SVG `feColorMatrix` filters (Machado matrices, `color-interpolation-filters: sRGB`) on the
  device canvas, and a blur for low vision; the frames are not re-encoded.
- The headless CLI needs `--sim-helper` on iOS to read the native tree; without it the native-only checks are
  skipped.

## Acceptance results

- Integration check "audits the accessibility lab, shows its issues in the editor, and puts the device back
  after a full audit":
  - iOS (iPhone 17): 7 problems as you type; 13 issues, 13 VoiceOver stops, native tree 15; 8 in the code;
    12 outlined; baseline comparison; HTML, JSON and JUnit exports; full audit 13 issues with the appearance
    put back; a cancelled full audit stops and restores the device.
  - Android (Medium_Phone_API_37.0): 7 problems as you type; 16 issues, 13 TalkBack stops, native tree 14;
    8 in the code; 15 outlined; full audit 16 issues.
- Full suites pass on both platforms (16/16); daemon tests 48/48; extension unit tests 109/109.
- CLI on iOS with `--sim-helper`: exit 1, 5 errors, 7 warnings, 1 suggestion; writes `accessibility.html`,
  `.json` and `.xml`.
- By hand (iOS, VS Code 1.149): the 7 typing problems show in Problems with their EN / WCAG references; the
  Accessibility tab audited the lab ("44 elements checked: 5 errors, 7 warnings, 1 suggestion", VoiceOver
  13 stops, Native tree 15 with 2 native only) and added the audit diagnostics; Outline drew the numbered,
  severity-coloured boxes on the device; Deuteranopia recoloured the device view.

## Gaps, risks, open questions

- Two rule implementations for the editor checks (Kotlin PSI and TS AST): shared fixtures are mandatory, and a
  later step could make the TS version the only one by running it in the JetBrains plugin through Node; not
  planned now.
- "With the IDE already running, the command runs in it" (`processExternalCommandLine`): the daemon CLI could
  find a running daemon for the project through `~/.dockside/instances/` and forward the audit, sharing its
  device and Metro. To decide; the first version always runs standalone.
- The headless CLI needs a JRE or the native image from daemon packaging; CI users must be able to download it
  without VS Code.
- `source.fixAll.dockside` runs on save if users add it to `editor.codeActionsOnSave`; document it, do not
  enable it by default.
- WCAG "understanding" links in `Diagnostic.code.target` are a VS Code addition; confirm the URL pattern for
  WCAG 2.2 criteria.
