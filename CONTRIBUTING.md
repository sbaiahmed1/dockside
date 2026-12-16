# Development

## Repository

```
core/              Kotlin code shared by the JetBrains plugin and the daemon
plugin/            JetBrains plugin (IntelliJ Platform Gradle Plugin 2.x)
daemon/            The process the VS Code extension runs, built on core/
vscode/            VS Code extension
sim-helper/        Swift package: iOS streaming, input and video encoding
android-helper/    Java helper run on the Android device for the accessibility tree
runtime-js/        TypeScript injected into the app over the DevTools protocol
packages/preview/  npm package dockside-preview
packages/mcp/      npm package dockside-mcp
examples/expo-app/ Expo app used for manual and automated testing
website/           The landing page
```

## How it works

- **iOS**: a bundled Swift helper reads the simulator's framebuffer through CoreSimulator and sends touch,
  keys, buttons and rotation.
- **Android**: the emulator's own gRPC API, for frames, multi-touch, keys and rotation.
- **The app**: no Metro or Babel patching. Dockside talks to the app over the DevTools protocol through
  Metro's inspector proxy, injects `runtime-js`, and shares its single connection with the editor's debugger
  through a local proxy.
- **Unloading the plugin**: the IDE cancels the plugin's coroutines and waits for them before it disposes
  the services that kill the helper processes. A coroutine that blocks on a process's output wraps the read in
  `stopOnCancel` (`core/…/util/Cancellation.kt`), which kills the process when the coroutine is cancelled.
  Otherwise the unload waits until the process ends by itself.
- **VS Code**: the extension starts the daemon, which runs the same Kotlin code as the JetBrains plugin. See
  [docs/vscode](docs/vscode).

## Build and run

Needs JDK 17+ to run Gradle (JDK 25 is provisioned for compilation) and Node.js for the runtime bundle.

```bash
./gradlew :plugin:runIde          # sandbox WebStorm with the plugin, opening examples/expo-app
./gradlew :plugin:buildPlugin     # plugin/build/distributions/dockside-<version>.zip
./gradlew :plugin:verifyPlugin    # JetBrains Plugin Verifier
```

`localIdePath` in your own `~/.gradle/gradle.properties` points at an installed IDE. Without it, Gradle downloads
WebStorm.

### The VS Code extension

```bash
./gradlew :daemon:installDist              # the daemon the extension starts
./gradlew :daemon:generateProtocolTypes    # vscode/src/protocol/generated.ts, after protocol changes
cd vscode
npm ci
npm run build                              # dist/extension.js and media/webview.js
npm run typecheck && npm test              # unit tests (vitest)
DOCKSIDE_JAVA_HOME=<JDK 21+> npm run test:integration   # in a downloaded VS Code, on examples/expo-app
```

Run from the repository, the extension finds the daemon in `daemon/build/install` and the simulator helper in
`sim-helper/.build`. Set `dockside.daemon.javaHome` to a JDK 21 or later if `JAVA_HOME` is older, and
`dockside.daemon.path` to run another daemon. The daemon's log is in the "Dockside" output channel.
`vscode/README.md` is the extension's Marketplace page.

## Tests

```bash
./gradlew :plugin:test                                   # unit tests
(cd runtime-js && npm test)                              # injected runtime
(cd sim-helper && swift test)                            # helper
DOCKSIDE_DEVICE_TESTS=1 DOCKSIDE_TEST_PLATFORM=ios DOCKSIDE_TEST_DEVICE=<udid> ./gradlew :plugin:test
DOCKSIDE_DEVICE_TESTS=1 DOCKSIDE_TEST_PLATFORM=android ./gradlew :plugin:test
```

The device tests boot devices, build and launch `examples/expo-app`, and exercise every feature against the
running app.

## Releasing

Every package is released at once, at one version: push a branch named after it.

```
git push origin HEAD:release/0.5.0
```

The release workflow releases the JetBrains plugin, the VS Code extension, `dockside-mcp` and
`dockside-preview` at 0.5.0, then publishes them to the JetBrains Marketplace, the VS Code Marketplace, Open VSX
and npm. Write commits scoped by package (`feat(mcp): …`, `fix(vscode): …`) so each one goes in the right changelog.
Details: [packages/README.md](packages/README.md#releasing),
[docs/vscode/foundations/build-ci-release.md](docs/vscode/foundations/build-ci-release.md) and, for signing the
iOS helper, [docs/release.md](docs/release.md).

## Licence

MIT, see [LICENSE](LICENSE). [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) lists the included third-party
code.
