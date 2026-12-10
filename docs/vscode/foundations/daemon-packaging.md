# Daemon packaging

**Phase:** P0 · **Status:** in progress (distribution and the `a11y` subcommand done; no bundled runtime yet, so the VSIX
carries no daemon)

## Goal

Ship the Kotlin daemon inside the VS Code extension so that it starts without the user installing Java,
starts fast enough that the device appears soon after the window opens, and passes macOS Gatekeeper next to
`dockside-sim-helper`. In the JetBrains plugin none of this exists: the IDE's JVM runs the code and the
plugin ZIP only adds `bin/dockside-sim-helper`.

## JetBrains reference

- `plugin/build.gradle.kts`:
  - `buildSimHelper`: `swift build -c release --arch arm64 --arch x86_64` (universal binary), copied from
    `.build/out` or `.build/apple`.
  - `signSimHelper`: `codesign --force --options runtime` with `sim-helper/dockside-sim-helper.entitlements`,
    identifier `dev.dockside.sim-helper`, identity from `DOCKSIDE_SIGN_IDENTITY` (ad hoc `-` otherwise).
  - `notarizeSimHelper`: `ditto` to a ZIP, `xcrun notarytool submit --keychain-profile
    $DOCKSIDE_NOTARY_PROFILE --wait`. A bare executable cannot be stapled; Gatekeeper looks the ticket up
    online.
  - `PrepareSandboxTask`: puts the signed helper in `<plugin>/bin` with mode `rwxr-xr-x`, and
    `sim-helper/THIRD_PARTY_NOTICES` as `sim-helper-NOTICES.txt`.
- `plugin/src/main/kotlin/dev/dockside/device/ios/SimHelper.kt`: finds the helper next to the plugin's jar and
  sets the executable bit again, because ZIP extraction may drop it.
- `.github/workflows/plugin.yml`: builds on `macos-latest` with Temurin JDK 25 and checks that the ZIP holds
  `dockside/bin/dockside-sim-helper` and `runtime/dockside-runtime.js`.

## Core work

### What the daemon needs from the Java platform

From the imports of the packages that move to `core` ([core-extraction.md](core-extraction.md)):

| Module | Why |
|---|---|
| `java.base` | everything |
| `java.net.http` | `HttpClient` (Metro status, symbolication, Figma, CDP WebSocket in `project/Metro.kt` and `cdp/`) |
| `jdk.httpserver` | `com.sun.net.httpserver` (MCP endpoint in `mcp/DocksideMcpServer.kt`) |
| `java.desktop` | `java.awt.image` and `javax.imageio` (frames, contrast, motion, previews, recordings, store icons) |
| `java.xml` | `javax.xml.parsers` (one use in `release/`) |
| `java.management` | the low-memory trigger (`MemoryMXBean`) that replaces `LowMemoryWatcher` |
| `jdk.unsupported` | Netty inside `grpc-netty-shaded` uses `sun.misc.Unsafe` |
| `jdk.crypto.ec` | TLS to HTTPS services (Figma API, Expo) |

Libraries: `core`'s jar, Kotlin standard library, kotlinx-coroutines, kotlinx-serialization-json,
`grpc-netty-shaded`, `grpc-stub`, `grpc-protobuf`, `protobuf-java`, `javax.annotation-api`.

### Option A: jlink'd JRE

A trimmed Java 25 runtime made with `jlink --add-modules <list above> --strip-debug --no-man-pages
--no-header-files --compress zip-6`, plus the jars, started as `runtime/bin/java -cp 'lib/*'
dev.dockside.daemon.MainKt --stdio`.

### Option B: GraalVM native-image

One executable compiled ahead of time from the same jars.

### Comparison

| | jlink'd JRE | GraalVM native-image |
|---|---|---|
| Same code paths as the JetBrains plugin | yes, same JVM and JIT | no: closed world, different GC, build-time initialisation |
| Reflection | none to configure: kotlinx.serialization uses generated serializers; JSON-RPC is hand-written | serializers are fine; any reflective lookup (for example `Class.forName`, resource bundles) needs configuration |
| gRPC and Netty | work as on any JVM | need reachability metadata for Netty and gRPC; `grpc-netty-shaded` relocates Netty, so generic Netty metadata may not apply (to verify) |
| AWT and ImageIO | headless AWT works on macOS | AWT support in native-image on macOS is limited (to verify); `core` uses `BufferedImage` and `ImageIO` in several places |
| Size (estimate, to measure) | runtime with `java.desktop` about 50 to 60 MB on disk, plus about 15 MB of jars | one binary, about 60 to 90 MB |
| Startup to `daemon.hello` answered (estimate) | about 0.4 to 0.8 s; less with an AppCDS archive made at build time | tens of milliseconds |
| Memory at idle (estimate) | about 100 to 200 MB resident; tunable with `-Xmx`, `-XX:+UseSerialGC` | about 40 to 80 MB |
| Build | seconds, any JDK 25; can target another OS with that OS's `jmods` (to verify) | minutes and several GB of RAM per target; one native build per OS and CPU |
| Signing on macOS | `bin/java` and every `.dylib` under `lib/` signed with the hardened runtime; the JIT needs `com.apple.security.cs.allow-jit` | one binary to sign; no JIT entitlement |
| Debugging a user's problem | `jcmd`, thread dumps, JFR | limited |

### Recommendation

Use the **jlink'd JRE** for P0 to P4. It runs the code exactly as the JetBrains plugin does, needs no
reflection or AWT work, and builds in seconds. Cut the startup cost with an AppCDS archive
(`-XX:ArchiveClassesAtExit` during the build, `-XX:SharedArchiveFile` at run time) and by starting the daemon
on activation, before any view opens. Revisit native-image after P4 if startup or memory are real complaints;
the daemon's tests then tell whether it behaves the same.

### Layout in the VSIX

```
vscode/
  bin/
    dockside-sim-helper            (darwin targets only; universal binary, signed and notarized)
    sim-helper-NOTICES.txt
  daemon/
    runtime/                       (jlink output for the target)
    lib/*.jar
    dockside.jsa                   (AppCDS archive)
```

One platform-specific VSIX per target: `darwin-arm64` and `darwin-x64` (iOS and Android), then
`linux-x64` and `win32-x64` (Android only, no `sim-helper`). `vsce package --target <target>` builds each
(verified with Context7: platform-specific extensions, targets `darwin-arm64`, `darwin-x64`, `linux-x64`,
`win32-x64` and others).

### Signing and notarization on macOS

Reuse the existing tasks and secrets (`DOCKSIDE_SIGN_IDENTITY`, `DOCKSIDE_NOTARY_PROFILE`):

1. `signSimHelper` as today.
2. A new `signDaemonRuntime`: `codesign --force --options runtime --timestamp` on every Mach-O file under
   `daemon/runtime/` (`bin/java`, `lib/**/*.dylib`, `lib/jspawnhelper`), `bin/java` with an entitlements file
   that allows the JIT (`com.apple.security.cs.allow-jit`).
3. A new `notarizeDaemon`: one ZIP with the signed runtime and the signed helper, sent with
   `xcrun notarytool submit --wait`, like `notarizeSimHelper`.
4. Ad hoc signatures when no identity is set, as for local builds today.

## VS Code surface

- The extension (`vscode/src/daemon/launch.ts`) runs `<extension>/daemon/bin/dockside-daemon` with
  `JAVA_HOME` set to `<extension>/daemon/runtime` when that folder exists, and passes the helper's path. It does
  not set the executable bit yet.
- `dockside.daemon.javaHome` points at a JDK when no runtime is bundled (development).
- A setting `dockside.daemon.path` (machine scope) points at a daemon built from source, for development
  ([settings.md](settings.md)).
- `dockside.daemon.jvmArgs` (machine scope, hidden from the Settings UI by default) for memory tuning.

## Sub-features

- [x] **Daemon distribution**: `:daemon:installDist`-style layout with `lib/*.jar` and a `main`. The launcher
  passes `--sun-misc-unsafe-memory-access=allow` for Netty, so JDK 25 writes no warnings to stderr.
  - core: none.
  - protocol: `--stdio`, `--root`, `--sim-helper`, `--data-dir`, `--log-dir` arguments.
  - extension: runs `bin/dockside-daemon` with those arguments, `JAVA_HOME` from the bundled runtime or
    `dockside.daemon.javaHome`.
  - test: start it by hand and answer `daemon.hello`.
- [ ] **jlink runtime per target** (missing: no jlink task; the extension side is ready) with the module list above.
  - core: none.
  - protocol: none.
  - extension: none.
  - test: `jdeps --print-module-deps` on the jars matches the list; a missing module fails the build.
- [ ] **AppCDS archive** (missing) made at build time.
  - core: none.
  - protocol: none.
  - extension: passes `-XX:SharedArchiveFile`.
  - test: time from spawn to `daemon.hello` answered, with and without the archive, on an Apple silicon Mac.
- [ ] **Signing and notarization** (missing for the runtime; only `signSimHelper` / `notarizeSimHelper` exist, in `plugin/build.gradle.kts`) of the runtime with the helper.
  - core: none.
  - protocol: none.
  - extension: none.
  - test: `codesign --verify --deep --strict` and `spctl --assess` on the unpacked VSIX contents; a fresh macOS
    user account starts the daemon from an installed VSIX without a Gatekeeper prompt.
- [ ] **Platform-specific VSIX** (missing: `package` is `vsce package --no-dependencies` with no `--target`, `@vscode/vsce` is not a dependency, and `.vscodeignore` ships no `daemon/` or `bin/`) for each target.
  - core: none.
  - protocol: none.
  - extension: `vsce package --target …` in CI ([build-ci-release.md](build-ci-release.md)).
  - test: the CI checks each VSIX contains the runtime, the jars and, on darwin targets, the helper.
- [x] **Command-line subcommands**: the same distribution runs `dockside-daemon a11y <app root> --platform
  ios|android --out <dir>`, the headless accessibility audit for CI that replaces the plugin's
  `dockside-a11y` app starter (`a11y/HeadlessAudit.kt`, run today through `runA11yAudit` in
  `plugin/build.gradle.kts`, which needs a licensed IDE sandbox).
  - core: the headless audit entry point ([core-extraction.md](core-extraction.md)).
  - protocol: none (arguments, exit code, report files; see [daemon-protocol.md](daemon-protocol.md)).
  - extension: none. A launcher script `bin/dockside-daemon` in the distribution so CI can call it without
    VS Code; publishing it outside the VSIX (a ZIP on GitHub Releases) is an open question.
  - test: the report on `examples/expo-app` matches the plugin's `runA11yAudit` report.
- [ ] **Startup and memory budget** (missing: no measured numbers yet) measured and written down here.
  - test: cold start under 1.5 s and idle memory under 250 MB on an Apple silicon Mac, as a first target.

## Depends on

- [core-extraction.md](core-extraction.md), [daemon-protocol.md](daemon-protocol.md).

## Acceptance

- Install the darwin-arm64 VSIX on a Mac with no JDK installed. Open `examples/expo-app`. The daemon starts,
  the device list appears, the iOS simulator streams, and macOS shows no security prompt.
- Same on an Intel Mac with the darwin-x64 VSIX.

## Gaps, risks, open questions

- Size and startup numbers above are estimates. Measure them in P0 before the recommendation is final.
- Whether files extracted from a VSIX installed by VS Code carry the quarantine attribute (which would make
  Gatekeeper check notarization) is not verified. Notarize anyway.
- Whether the executable bit survives `vsce` packaging and VS Code's install is not verified, and the extension
  does not set it yet (`launch.ts` has no chmod).
- Cross-target jlink (making the linux and windows runtimes on a macOS runner from those platforms' `jmods`) is
  not verified. Fallback: build each runtime on a runner of its own OS.
- GraalVM native-image facts in the table (AWT on macOS, Netty metadata for the shaded package) are not
  verified with Context7; they only matter if native-image is reconsidered.
- The VS Code Marketplace and Open VSX size limits for a VSIX of this size are not verified.
