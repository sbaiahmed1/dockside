# Accessibility

**Phase:** P3 · **Status:** not started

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
| `a11y.audit` | request | `{}` → `AuditResult \| null` |
| `a11y.fullAudit` | request | `{ steps?: ("motion"\|"text"\|"display"\|"spacing"\|"dark"\|"contrast"\|"landscape"\|"rtl"\|"talkback")[] }` → `AuditResult \| null` (progress through `task/progress`) |
| `a11y.auditAllScreens` | request | `{}` → `AuditResult \| null` (per-screen results inside) |
| `a11y.cancel` | request | `{}` → `{}` (settings restored) |
| `a11y.locate` | request | `{}` → `{ locations: [{ issueIndex, file, line, column }] }` (creation sites mapped through Metro's source maps) |
| `a11y.open` | request | `{ issueIndex }` or `{ focusIndex }` → `{ file, line, column } \| null` |
| `a11y.setOutlined` | request | `{ on: boolean }` → `{}` |
| `a11y.saveBaseline` | request | `{}` → `{ file } \| null` |
| `a11y.export` | request | `{ format: "html" \| "json" \| "junit", path: string }` → `{ path }` |
| `a11y.references` | request | `{}` → `{ rules: Record<string, { enV3?, enV4?, wcag?, title, short, description }> }` |
| `a11y/result` | event | `{ result: AuditResult \| null, comparison?: { new: number[], open: number[], fixed: BaselineEntry[], savedAt } }` |
| `a11y/locations` | event | `{ locations: [{ file, line, column, rule, severity, title, message, reference }] }` (feeds editor diagnostics) |
| `a11y/outline` | event | `{ items: [{ rect: NormalizedRect, severity, number }] } \| null` |

`AuditResult` serializes the Kotlin class: `platform`, `checked`, `screenReader`, `issues: A11yIssue[]` (rule,
severity, message, title, reference, element, owners, frame, file?, line?), `focus: FocusStop[]`, `native`,
`inventory`, `screens: ScreenAudit[]`, screenshot paths.

Headless CI: the daemon binary gets a command-line mode, replacing the `ApplicationStarter`:

```
dockside-daemon a11y <project> [--platform ios|android] [--device <name or id>] [--scope screen|full|all]
    [--route <path>] [--preview <title>] [--out <dir>] [--metro-port <port>] [--fail-on error|warning|none]
```

Same arguments as `HeadlessAudit.USAGE`, same outputs (`accessibility.json`, `accessibility.xml`,
`accessibility.html`) and exit codes (1 errors, new errors only against a baseline; 0 none; 2 wrong arguments;
3 the app could not be audited). It needs no VS Code and no JetBrains IDE.

## VS Code surface

- Webview view `dockside.accessibility`: tabs Issues / Screen reader / Native tree, summary line ("N elements
  checked: … errors, … warnings, … suggestions."), baseline marks (new / fixed), progress text.
- Commands: `dockside.a11y.audit`, `dockside.a11y.fullAudit`, `dockside.a11y.auditAllScreens`,
  `dockside.a11y.saveBaseline`, `dockside.a11y.export` (`window.showSaveDialog` with filters HTML / JSON /
  JUnit XML, default `accessibility-report.html`; HTML opened with `env.openExternal`),
  `dockside.a11y.outline.toggle`, `dockside.a11y.filter.errors|warnings|suggestions`,
  `dockside.a11y.fixAllInFile`, `dockside.colorVision.set` (QuickPick of the six modes).
- Diagnostics: one `DiagnosticCollection` "Dockside accessibility" for both sources (replaces the
  `LocalInspectionTool` and the `ExternalAnnotator`): range = the tag name of the JSX opening element; severity
  ERROR / WARNING / INFO → `DiagnosticSeverity.Error` / `Warning` / `Information`; `code` = `{ value: rule,
  target: <WCAG understanding URL> }`; `source` "Dockside".
- Code actions: `CodeActionProvider` with `CodeActionKind.QuickFix` per diagnostic (replaces `LocalQuickFix`),
  plus `source.fixAll.dockside` (replaces "Fix all 'React Native accessibility' problems in file").
- Setting: `dockside.accessibility.checkWhileTyping` (boolean, default `true`) replaces enabling the inspection
  in Settings → Editor → Inspections.
- Colour vision is a CSS/SVG filter (`feColorMatrix` with the `ColorVision` matrices, `blur()` for low vision) on
  the device view's frame element.

## Sub-features

- [ ] **Run Audit**: the screen shown now.
  - core: `audit()` (`a11yAudit` handler, native tree, contrast from pixels, configuration issues).
  - protocol: `a11y.audit`, `a11y/result`.
  - extension: action; audit once when the view is first shown; summary line.
  - test: `AccessibilityParsingTest` stays; e2e on `a11y-lab.tsx` on both platforms expects the lab's known rules.
- [ ] **Issues table**: severity, rule title, reference, element, message; double-click opens the code.
  - core: `open(issue)` (creation site, or configuration file and line).
  - protocol: `a11y.open`.
  - extension: sortable table; `showTextDocument` at the location.
  - test: webview unit test; e2e opens `a11y-lab.tsx` at the defect line.
- [ ] **Severity filters**: Show Errors / Warnings / Suggestions.
  - core: none.
  - protocol: none.
  - extension: three toggles kept in workspace state.
  - test: webview unit test.
- [ ] **Screen reader order**: each stop, what it announces, VoiceOver or TalkBack per platform.
  - core: `AuditResult.focus`, `open(stop)`.
  - protocol: in `a11y/result`; `a11y.open { focusIndex }`.
  - extension: tab titled "<reader> (N stops)".
  - test: e2e.
- [ ] **Native tree**: what the OS exposes, compared with the React model; native-only controls audited.
  - core: `NativeAccessibility` with `sim-helper --accessibility` and `android-helper`.
  - protocol: in `a11y/result`.
  - extension: tab with the elements, mismatches marked.
  - test: `NativeAccessibilityTest` stays; e2e checks the tab bar items appear on iOS.
- [ ] **Run Full Audit**: motion and flashing (7.5 s watch), largest text, largest display size (Android),
  text spacing, dark mode, Increase Contrast (iOS), landscape, right-to-left, TalkBack walk (Android),
  Reduce Motion re-check; settings and screen restored.
  - core: `fullAudit(steps)`, `MotionDetector` on the daemon's frame stream, `TalkBackWalk`,
    `DeviceSettingsService` snapshots.
  - protocol: `a11y.fullAudit`, `task/progress`, `a11y.cancel`.
  - extension: progress notification, cancellable.
  - test: `MotionDetectorTest`, `LastChecksTest` stay; e2e on both platforms checks the device is back in light
    mode, portrait, normal text size.
- [ ] **Audit Every Screen**: every Expo Router route or React Navigation screen, skipped ones with a reason,
  consistency across screens.
  - core: `auditAllScreens`, `combine`, `Consistency.issues`.
  - protocol: `a11y.auditAllScreens`.
  - extension: per-screen grouping in the Issues tab; skipped routes listed.
  - test: `ConsistencyTest` stays; e2e on `examples/expo-app` visits index, explore, a11y-lab, dev-lab, tour.
- [ ] **Outline issues on device**: numbered rectangles coloured by severity.
  - core: `setOutlined`, frames from the result.
  - protocol: `a11y.setOutlined`, `a11y/outline`.
  - extension: device view overlay layer; turned off when the view is disposed.
  - test: e2e asserts the event carries one rect per located issue.
- [ ] **Baseline**: `.dockside/accessibility-baseline.json`; later audits show new, open and fixed.
  - core: `Baseline` (fingerprints ignore positions and measured values).
  - protocol: `a11y.saveBaseline`, `comparison` in `a11y/result`.
  - extension: "new" badge, a Fixed section; message with the saved path.
  - test: `BaselineExportsTest` stays.
- [ ] **Exports**: HTML conformance report (every clause 11 criterion, EN V3.2.1 and V4.1.1 with WCAG numbers,
  status per screen, screenshots with numbered outlines; never "passed"), JSON, JUnit XML.
  - core: `ConformanceReport.html`, `Exports.json`, `Exports.junit` (comparison computed at export time).
  - protocol: `a11y.export`.
  - extension: save dialog; app name and device name supplied by the daemon.
  - test: `ConformanceReportTest`, `BaselineExportsTest` stay; e2e writes all three.
- [ ] **Checks while you type**: the eleven code rules on JSX elements imported from `react-native`.
  - core: `a11y.references` for the reference text.
  - protocol: `a11y.references`.
  - extension: port `AccessibilityJsxInspection.problems` and the `JsxA11y` helpers to TS on the TS AST (local
    names from `import { … as … } from "react-native"`; `JsxAttribute` literals `"x"`, `{'x'}`, `{false}`, `{-1}`;
    content text; labelled children); recompute on `workspace.onDidChangeTextDocument` (debounced) and
    `onDidOpenTextDocument`; message "<message> (<short reference>)".
  - test: port every case of `AccessibilityJsxInspectionTest` to an extension unit test with identical
    expectations; both suites read the same fixture files.
- [ ] **Audit issues in the editor**: the last audit's issues on the JSX that created them.
  - core: `locate` → `locations`.
  - protocol: `a11y/locations`.
  - extension: find the JSX element starting on the line (port of `AuditIssueAnnotator.tagAt`), dedupe by rule
    and element, skip rules the typing check already reports there, message "Accessibility: <title>. <message>
    (<reference>)".
  - test: e2e: audit `a11y-lab.tsx`, assert diagnostics on its defect lines.
- [ ] **Quick fixes**: add role (button / header), add label (suggested from the icon name or image file),
  mark image decorative, label from placeholder, add `autoComplete`, remove `allowFontScaling` /
  `maxFontSizeMultiplier` / `focusable` / `tabIndex`, add increment/decrement actions, underline a link,
  rename `onPressIn`→`onPress` and `onTouchStart`→`onTouchEnd`.
  - core: none.
  - protocol: none.
  - extension: port `fixesFor`, `iconLabel`, `suggestedLabel`, `purposeOf` to TS; each fix a `WorkspaceEdit`
    (insert attribute after the last attribute, remove attribute with its leading space, rename attribute
    name); `isPreferred` on the first fix.
  - test: unit tests per fix kind; e2e: apply "add label" on the lab's icon button, Fast Refresh, re-audit, the
    issue is gone on both platforms.
- [ ] **Fix all in file**: first fix of every problem, each element with its own suggested label.
  - core: none.
  - protocol: none.
  - extension: `source.fixAll.dockside` code action and `dockside.a11y.fixAllInFile` command; one combined
    `WorkspaceEdit`.
  - test: unit test on the lab file fixture.
- [ ] **Colour vision and low vision on the device view**.
  - core: matrices from `ColorVision` published as constants (shared JSON).
  - protocol: none (client-side filter).
  - extension: QuickPick in the device view toolbar; SVG `feColorMatrix` filter.
  - test: webview test renders a red/green frame and checks greyscale has no saturation (as `ColorVisionTest`).
- [ ] **Headless CI audit**: `dockside-daemon a11y …`.
  - core: `HeadlessAudit.parse`/`run` on `DocksideContext`; the run starts Metro, builds and launches as the
    JetBrains command does.
  - protocol: none (CLI entry of the daemon, see [daemon-packaging.md](../foundations/daemon-packaging.md)).
  - extension: none; documented in the extension README and as a GitHub Actions example.
  - test: CI job on macOS runs it against `examples/expo-app` on the iOS simulator and an Android emulator,
    expects exit code 1 on the lab and the three report files.
- [ ] **Agent audit**: `rn_accessibility_audit` works unchanged through [agents/mcp.md](../agents/mcp.md).
  - core / protocol / extension / test: as in that document.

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
