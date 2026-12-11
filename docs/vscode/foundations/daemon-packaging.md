# Daemon packaging

**Phase:** P0 · **Status:** in progress (the darwin-arm64 VSIX with the daemon, its runtime and class archive is built
signed with a Developer ID and notarized, on this Mac and on CI, and tested; the other targets remain)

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
| `java.xml` | `javax.xml.parsers` (one use in `release/`); comes with `java.desktop` |
| `jdk.unsupported` | Netty inside `grpc-netty-shaded` uses `sun.misc.Unsafe` |
| `java.compiler`, `java.instrument`, `java.naming`, `java.sql` | named by `jdeps` for the gRPC, Guava and Gson jars |
| `jdk.naming.dns` | the JNDI DNS provider Netty resolves names with (a service: `jdeps` cannot see it) |
| `jdk.crypto.ec` | TLS to HTTPS services (Figma API, Expo); a service as well |
| `jdk.zipfs` | the zip file system provider; a service as well |

The list is `runtimeModules` in `daemon/build.gradle.kts`. `checkRuntimeModules` runs `jdeps --print-module-deps`
on the jars and fails the build when it names a module the list leaves out. `java.management` is not needed: no
code uses `MemoryMXBean` (the low-memory trigger was never written).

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

One platform-specific VSIX: `darwin-arm64` (iOS and Android). The extension supports Apple silicon Macs only
(owner's decision, 2026-12-11): no Intel Macs (`darwin-x64`), and Linux (`linux-x64`) and Windows (`win32-x64`)
are skipped for now. `vsce package --target <target>` builds each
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
- [x] **jlink runtime per target** (done: `:daemon:jlinkRuntime`, host target only; checked by `:daemon:checkRuntimeModules`)
  with the module list above.
  - core: none.
  - protocol: none.
  - extension: none.
  - test: `jdeps --print-module-deps` on the jars matches the list; a missing module fails the build.
- [x] **AppCDS archive** (done: `:daemon:trainClassArchive`, `dockside.jsa`; the extension passes it and restores the jar
  times it checks) made at build time.
  - core: none.
  - protocol: none.
  - extension: passes `-XX:SharedArchiveFile`.
  - test: time from spawn to `daemon.hello` answered, with and without the archive, on an Apple silicon Mac.
- [x] **Signing and notarization** (done for darwin-arm64: `stageBundle` signs the runtime and the jars' macOS
  libraries, `signSimHelper` the helper, and `npm run package` notarizes the stage) of the runtime with the helper.
  - core: none.
  - protocol: none.
  - extension: none.
  - test: `codesign --verify --deep --strict` and `spctl --assess` on the unpacked VSIX contents; a fresh macOS
    user account starts the daemon from an installed VSIX without a Gatekeeper prompt.
- [ ] **Platform-specific VSIX** (partly: `npm run package` builds and checks the VSIX of the machine's own target;
  the CI job is missing) for each target.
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
- [x] **Startup and memory budget** (done: see "Measured" below) measured and written down here.
  - test: cold start under 1.5 s and idle memory under 250 MB on an Apple silicon Mac, as a first target.

## Settled

- **Build.** `./gradlew :daemon:bundle` writes `daemon/build/bundle/<target>/daemon`. It holds `bin/` and `lib/` from
  `installDist`, `runtime/` from `jlinkRuntime`, `NOTICES.txt` and `dockside.jsa`. Only the host's target can be built.
  The Temurin JDK has no `jmods` folder, so jlink links from the JDK's own runtime image. Each target needs a machine
  of its own OS and CPU, and `-Ptarget=<another>` fails and says so.
- **Runtime.** It is 80 MB on disk, with `--strip-debug --no-man-pages --no-header-files --compress zip-6` and
  `--generate-cds-archive`. The last one is the base class archive that the daemon's archive builds on.
- **Class archive.**
  - `trainClassArchive` runs the bundled daemon once over stdio with `-XX:ArchiveClassesAtExit`. The run sends
    `daemon.hello` on an empty folder, then `device.list`, `mcp.info` and `daemon.shutdown`.
  - The archive records each jar's modification time and refuses jars whose time changed. Unpacking a VSIX gives
    them the time of the install. So the build stamps the jars with a fixed time (2000-01-01, `JAR_TIME_MS`), and
    `prepareBundle` in `launch.ts` puts it back before each start.
  - The extension passes `-XX:SharedArchiveFile` only to the bundled launcher on the bundled runtime.
  - An archive the JVM cannot use is skipped with a warning. The launcher sends the JVM's warnings to stderr
    (`-Xlog:all=warning:stderr`), because by default they go to stdout, which carries JSON-RPC.
- **Modes.** `vsce` keeps the files' modes, and VS Code's install keeps them too: the launcher, `java`, `jspawnhelper`
  and the helper arrive executable. `prepareBundle` sets them again anyway, as the plugin does for its helper. The
  signing task copies the helper without its executable bit, so the package script sets it on the staged copy.
- **Packaging.**
  - `npm run package [-- --target <t>]` runs `vscode/scripts/package.mjs`. It builds the daemon bundle and the signed
    helper, then the extension.
  - It stages everything in `vscode/build/vsix/<target>`, never in `vscode/` itself, so a development host keeps
    using `daemon/build/install`.
  - It runs `vsce package --target` (`@vscode/vsce` 4.1.1) to `vscode/build/dockside-<target>-<version>.vsix`.
  - Then it checks the VSIX: the extension bundles, the runtime, the archive, the jars and the notices are present,
    and the launcher, `java`, `jspawnhelper` and the helper are executable.
  - `package.json` now names the repository, so `vsce` runs without asking anything.
- **Notices.** `daemon/THIRD_PARTY_NOTICES` lists the bundled jars and their licences, and ships as
  `daemon/NOTICES.txt`. `checkNotices` fails the build when a jar is not named in it. The runtime keeps its `legal/`
  folder.
- **Signatures.**
  - jlink copies Temurin's native files unchanged: without a signing identity, all 31 Mach-O files in `runtime/`
    keep the Eclipse Foundation's Developer ID signatures (team `JCDTMS22B4`), enough to run on the building Mac.
  - With `DOCKSIDE_SIGN_IDENTITY` (a "Developer ID Application" identity in the keychain), `stageBundle` signs, with
    the hardened runtime and a timestamp:
    - every Mach-O file under `runtime/`; executables get `daemon/runtime.entitlements` (`allow-jit`,
      `allow-unsigned-executable-memory`, `disable-library-validation`: Temurin's set without the debugging ones);
    - the macOS libraries inside the bundled copy of each jar. `grpc-netty-shaded` holds Netty's TLS library for
      arm64 (ad hoc signed) and x86_64 (unsigned), and the notary service rejects unsigned code inside jars. The
      jars in `installDist` are left as they are.
  - The class archive is made after signing, so it matches the signed jars.
  - `npm run package` with `DOCKSIDE_NOTARY_PROFILE` too (a `notarytool store-credentials` profile) checks the
    signatures, sends the whole stage as one ZIP to `xcrun notarytool submit --wait`, and stops with Apple's log
    unless the result is `Accepted`. Executables outside an app cannot be stapled: Gatekeeper looks the ticket up
    online, as for the plugin's helper.
  - Files installed from a local VSIX carry `com.apple.provenance` but no quarantine attribute.

### Measured

These numbers are from an Apple silicon Mac, Temurin 25.0.5, and VS Code 1.149.1 with the darwin-arm64 VSIX
installed in a fresh profile.

| | Result | Budget |
|---|---|---|
| VSIX | 73.6 MB, 188 files; unpacked: runtime 80 MB, jars 30 MB, `dockside.jsa` 14 MB, extension 11 MB | not set |
| Spawn to `daemon.hello` answered, standalone, median of 5 | 0.50 s with the archive, 0.59 s without; same on an empty folder and on `examples/expo-app` | — |
| Spawn to `daemon.hello` in VS Code (the extension's "ready in") | 1.32 s on a second start; 2.56 s on the first start after install (cold disk, and the start competes with VS Code's own) | 1.5 s |
| Resident memory | 121 MB 3 s after hello with the archive (141 MB without); 133 MB idle after 40 s in VS Code | 250 MB |

With the archive, 1,641 classes come from `dockside.jsa` and almost none from the jars.

## Depends on

- [core-extraction.md](core-extraction.md), [daemon-protocol.md](daemon-protocol.md).

## Acceptance

- Install the darwin-arm64 VSIX on a Mac with no JDK installed. Open `examples/expo-app`. The daemon starts,
  the device list appears, the iOS simulator streams, and macOS shows no security prompt.

### Results

Run on this Mac on 2026-12-10, on branch `feature/vscode-packaging`.

1. Partly: the darwin-arm64 VSIX was installed in VS Code 1.149.1 with a fresh profile and extensions folder, with
   no development path and the daemon settings left empty. Opening `examples/expo-app` started
   `<extension>/daemon/runtime/bin/java` with the archive, and the jars got the build time back. The daemon was
   "ready in" 1.32 s on the second start, and listed the iOS simulators, the physical iPhones and the Android AVD.
   Not run: a Mac with no JDK, and a downloaded copy (quarantine).
   Signed and notarized on 2026-12-11: Apple accepted the first submission (about 30 minutes, a new team's first).
   On the installed copy, the helper, `java`, `jspawnhelper` and `libjvm.dylib` pass `codesign --verify --strict`,
   and `spctl --assess --type open --context context:primary-signature` answers "accepted, source=Notarized
   Developer ID". All 31 runtime files and both Netty libraries carry the owner's team. The daemon was ready in
   1.36 s in VS Code (122 MB) and listed the devices.
2. Added: the integration suite (21 tests) passes with the daemon on the linked runtime
   (`DOCKSIDE_JAVA_HOME=daemon/build/bundle/darwin-arm64/daemon/runtime`). A small program on the runtime makes an
   HTTPS/2 request, loads the DNS provider and writes PNG images headless. gRPC to a running emulator is covered
   only by the module check.

## Gaps, risks, open questions

- CI signs with the Developer ID: the repository secrets `DOCKSIDE_SIGN_P12` (the identity's `.p12`, base64),
  `DOCKSIDE_SIGN_P12_PASSWORD` and `DOCKSIDE_SIGN_IDENTITY` go into a keychain of the run, deleted at its end
  (checked on 2026-12-11: the VSIX of a CI run carries the owner's team on the helper and all 31 runtime files).
  CI notarizes too, on `main` and on runs started by hand: an App Store Connect API key with Developer access, in
  the secrets `DOCKSIDE_NOTARY_KEY` (the `.p8`), `DOCKSIDE_NOTARY_KEY_ID` and `DOCKSIDE_NOTARY_ISSUER`, is written to
  a file of the run and passed to `notarytool --key/--key-id/--issuer` (`package.mjs` takes it as
  `DOCKSIDE_NOTARY_KEY_FILE`, `_KEY_ID` and `_ISSUER`, or a keychain profile as before). Checked on 2026-12-11 (run
  48766415809): Apple accepted the submission in 86 seconds, and `spctl` answers "Notarized Developer ID" for the
  helper, `java` and `libjvm.dylib` of the VSIX downloaded from the run.
- Whether files extracted from a VSIX that VS Code downloads from the Marketplace carry the quarantine attribute is
  still not verified. A local install does not set it. Notarize anyway.
- Linux and Windows, if they come back: their runtimes and archives are built on runners of those platforms, and
  `package.mjs` lists the VSIX with `unzip -Z`, which Windows runners lack.
- The first start after an install is 2.6 s, over the 1.5 s budget. Most of it is the cold disk and the window's
  own start, not the JVM. Starting the daemon later in activation, or after the window is up, may hide it.
- GraalVM native-image facts in the table (AWT on macOS, Netty metadata for the shaded package) are not verified
  with Context7; they only matter if native-image is reconsidered.
- The VS Code Marketplace and Open VSX size limits for a 74 MB VSIX are not verified.
