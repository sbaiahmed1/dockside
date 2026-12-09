# Dockside for VS Code

The VS Code extension of Dockside: the iOS simulator, the Android emulator or a phone beside your code, with the
tools of the JetBrains plugin coming one by one. It is a thin TypeScript layer over the Dockside daemon
(`../daemon`), which runs the same Kotlin core as the JetBrains plugin. The plan is in `../docs/vscode/`.

## Development

```sh
cd ..
./gradlew :daemon:installDist              # the daemon the extension starts
./gradlew :daemon:generateProtocolTypes    # src/protocol/generated.ts, after protocol changes
cd vscode
npm ci
npm run build                              # dist/extension.js and media/webview.js
npm run typecheck && npm test              # unit tests (vitest)
DOCKSIDE_JAVA_HOME=<JDK 21+> npm run test:integration   # in a downloaded VS Code, on examples/expo-app
```

Run from the repository, the extension finds the daemon in `../daemon/build/install` and the simulator helper in
`../sim-helper/.build`. Set `dockside.daemon.javaHome` to a JDK 21 or later if `JAVA_HOME` is older, and
`dockside.daemon.path` to run another daemon. The daemon's log is in the "Dockside" output channel.
