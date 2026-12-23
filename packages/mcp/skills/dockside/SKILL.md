---
name: dockside
description: Work on a running React Native or Expo app through Dockside's tools (rn_*, dockside_status) in WebStorm or VS Code. Use to check a UI change on the simulator or emulator, reproduce a bug, debug a red screen, a crash, a wrong value or a failing request, find why the app is slow, record a UI test, or check it before a store release.
---

# Dockside

Dockside's tools see and drive the app on the iOS Simulator or Android emulator that WebStorm or VS Code shows.
What each tool takes is in its own description. This is how to combine them.

## Start

1. `dockside_status` says what is missing: the editor, a device, the running app, Xcode, the Android SDK. Fix that first.
   Without that tool, run `rn_status` as a step of `rn_sequence`.
2. No device: `rn_list_devices`, then `rn_select_device`. Prefer one that is running.
3. App not connected: `rn_run_app`. A first build takes minutes. Later runs skip it unless native code changed.

## Check a change

1. Save the file. Fast Refresh applies it. Use `rn_reload` when state from before is in the way, and `rn_run_app` after a
   change to native code, `app.json` or a native dependency.
2. Go there: `rn_navigate` with a route, else tap. Every action answers with the screen, so read that answer instead of
   taking a screenshot.
3. Wait for what loads with `rn_await_element`, naming something only the finished screen has.
4. Check what the change was for: the text and state in the answer, and `rn_screenshot` for colour, spacing and images.
5. For a change that should only touch one place, such as a font or a shared component: before it, save the screens that use it
   with `rn_screen_compare` and `save`; after it, compare each. It names the parts that changed.
6. Read `rn_logs` with level `warn`. A screen that looks right can still log an error.

Say what you saw, not that it should work. If you could not check something, say which part.

## Find a bug

Reproduce it first, then `rn_timeline`: touches, requests, state changes and errors on one time axis usually show the cause.
Then follow the symptom:

| Symptom | Look at |
|---|---|
| Red screen or JavaScript error | `rn_logs` level `error`: the first error, with its file and line |
| App closes | `rn_crashes`, then `rn_native_logs` |
| Wrong or missing data | `rn_network_requests`, `rn_network_request_details`, then `rn_state` |
| Right data, wrong screen | `rn_inspect_at` for the component and its file, `rn_component_details` for its props and hooks |
| A request that fails or never ends | [references/network.md](references/network.md) |
| Slow, janky or growing memory | [references/performance.md](references/performance.md) |

Fix the cause in the source. `rn_component_edit` and `rn_state_jump` change the running app only: use them to test an idea,
then reload. A reload does not undo what `rn_storage`, `rn_sqlite` or `rn_evaluate_js` wrote to storage. Read the old value
before you write, and put it back after.

## Before a release

Read [references/release.md](references/release.md).

## Leave a UI test behind

Read [references/test.md](references/test.md).

## Rules

- Tap the point the screen gives for an element. Never work one out from a picture.
- Type passwords as `{{secret:NAME}}`. An unknown name answers with those there are. Ask the user to add the value to
  `.env.local`, never to tell it to you. Answers hide the values, except those under 4 characters, and those under 6 inside
  a longer word or number. A screenshot shows whatever the screen does.
- "Being used by another agent" means wait or look. Do not switch to another device to get around it.
- Put back what you changed: stored values, network rules and conditions, appearance, language, text size.
